package dev.hyperdesk

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.provider.Settings
import android.view.Display
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.hyperdesk.shell.ShellClient
import kotlinx.coroutines.delay
import androidx.compose.foundation.Image
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.layout.aspectRatio

object Sys {
    private val FLAGS = listOf("force_desktop_mode_on_external_displays", "enable_freeform_support", "force_resizable_activities")
    private const val SERVICE = "dev.hyperdesk/dev.hyperdesk.DeskService"

    fun canWrite(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    fun flagsOn(ctx: Context) = FLAGS.all { Settings.Global.getInt(ctx.contentResolver, it, 0) == 1 }

    fun enableFlags(ctx: Context) = FLAGS.forEach { Settings.Global.putInt(ctx.contentResolver, it, 1) }

    fun serviceOn(ctx: Context) =
        (Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: "")
            .split(':').any { it.startsWith("dev.hyperdesk/") }

    fun enableService(ctx: Context) {
        val cr = ctx.contentResolver
        val cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, if (cur.isEmpty()) SERVICE else "$cur:$SERVICE")
        Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
    }

    /**
     * HyperOS kills the app when it is swiped away from recents (or by "clear all"), and Android then lists the
     * taskbar service as crashed without starting it again. If the service is switched on but not running,
     * switch it off and on, which makes the system bind it afresh.
     */
    fun ensureServiceBound(ctx: Context) {
        val app = ctx.applicationContext
        if (!canWrite(app) || !serviceOn(app) || DeskService.instance != null) return
        val cr = app.contentResolver
        val others = (Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: "")
            .split(':').filter { it.isNotEmpty() && !it.startsWith("dev.hyperdesk/") }.joinToString(":")
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, others)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, if (others.isEmpty()) SERVICE else "$others:$SERVICE")
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        }, 700)
    }

    fun devOptionsOn(ctx: Context) = Settings.Global.getInt(ctx.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1

    fun wifiConnected(ctx: Context): Boolean {
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        return cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    fun open(ctx: Context, action: String) {
        try { ctx.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
    }

    fun monitor(ctx: Context): Display? = ctx.getSystemService(DisplayManager::class.java).displays
        .firstOrNull { it.displayId != 0 && it.flags and Display.FLAG_PRESENTATION != 0 }
}

class MainActivity : ComponentActivity() {
    private var showGuide by mutableStateOf(false)
    private val askNotifications = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) {
        // With or without the permission the service runs; without it the code is typed in the app instead.
        PairingService.start(this)
        Sys.open(this, Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
    }

    /** Start pairing: a notification takes the code while the system's pairing dialog stays open. */
    private fun startPairing() {
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            PairingService.start(this)
            Sys.open(this, Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        } else {
            askNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    private var onPhotoPicked: (() -> Unit)? = null
    private val pickPhoto = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            try {
                contentResolver.openInputStream(uri)?.use { input -> Wallpaper.photo.outputStream().use { input.copyTo(it) } }
                Prefs.wallpaper = -1
                DeskService.instance?.desk?.decor?.reloadWallpaper()
                onPhotoPicked?.invoke()
            } catch (_: Exception) {
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        window.decorView.postDelayed({ Sys.ensureServiceBound(this) }, 2500)
        // Someone who already has everything working does not need the guide.
        if (!Prefs.onboarded && Sys.canWrite(this) && Sys.flagsOn(this) && Sys.serviceOn(this) && ShellClient.connected) Prefs.onboarded = true
        // Installs from before pairing was recorded: find out quietly whether we are already paired.
        if (!Prefs.paired) Adb.probe(this)
        showGuide = !Prefs.onboarded || intent.getBooleanExtra("guide", false)
        setContent { DeskTheme { if (showGuide) SetupGuide() else SettingsScreen() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("guide", false)) showGuide = true
    }

    override fun onStart() {
        super.onStart()
        Adb.watchPairingPort(this)
    }

    override fun onStop() {
        Adb.stopWatching(this)
        super.onStop()
    }

    @Composable
    private fun SettingsScreen() {
        var flags by remember { mutableStateOf(Sys.flagsOn(this)) }
        var service by remember { mutableStateOf(Sys.serviceOn(this)) }
        var helper by remember { mutableStateOf(ShellClient.connected) }
        var running by remember { mutableStateOf(DeskService.instance != null) }
        var monitor by remember { mutableStateOf<String?>(null) }
        var autoMouse by remember { mutableStateOf(Prefs.autoMouse) }
        var panelOff by remember { mutableStateOf(Prefs.panelOff) }
        var wallpaper by remember { mutableStateOf(Prefs.wallpaper) }
        var scale by remember { mutableStateOf(Prefs.scale) }
        var accent by remember { mutableStateOf(Prefs.accent) }
        var taskbarLeft by remember { mutableStateOf(Prefs.taskbarLeft) }
        var dockDnd by remember { mutableStateOf(Prefs.dockDnd) }
        var photoVersion by remember { mutableStateOf(0) }
        onPhotoPicked = { wallpaper = -1; photoVersion++ }
        val photoPreview = remember(photoVersion) { if (Wallpaper.photo.exists()) Wallpaper.render(480, 200, -1).asImageBitmap() else null }
        var autoTouchpad by remember { mutableStateOf(Prefs.autoTouchpad) }
        var autoKeyboard by remember { mutableStateOf(Prefs.autoKeyboard) }
        var notifications by remember { mutableStateOf(Prefs.notifications) }
        var showPair by remember { mutableStateOf(false) }
        var code by remember { mutableStateOf("") }
        var port by remember { mutableStateOf("") }
        val canWrite = Sys.canWrite(this)

        LaunchedEffect(Unit) {
            while (true) {
                flags = Sys.flagsOn(this@MainActivity)
                service = Sys.serviceOn(this@MainActivity)
                monitor = Sys.monitor(this@MainActivity)?.let { d -> "${d.name} · ${d.mode.physicalWidth}×${d.mode.physicalHeight}" }
                helper = ShellClient.connected
                running = DeskService.instance != null
                delay(1000)
            }
        }
        // Android picks a new pairing port every time its pairing dialog opens; fill it in when we see it.
        LaunchedEffect(Adb.pairingPort) { if (Adb.pairingPort > 0) { port = Adb.pairingPort.toString(); showPair = true } }
        LaunchedEffect(Adb.status) { if (Adb.status.startsWith("Не сопряжен")) showPair = true }

        Box(Modifier.fillMaxSize().background(Color(0xFF0D0F12)).systemBarsPadding(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 760.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Label("HyperDesk", 28.sp, C.text, FontWeight.SemiBold)
                        Label("HDMI десктоп", 14.sp, C.dim)
                    }
                    Pill("Настройка") { showGuide = true }
                    Spacer(Modifier.width(10.dp))
                    val ready = monitor != null && flags && service && running && helper
                    Box(
                        Modifier.clip(CircleShape).background(if (ready) Color(0x334ADE80) else C.field).padding(horizontal = 12.dp, vertical = 6.dp),
                    ) { Label(if (ready) "Подключен" else if (monitor == null) "Не подключен" else "Требуется настройка", 12.sp, if (ready) C.ok else C.dim, FontWeight.Medium) }
                }

                Card("Status") {
                    StatusRow("Монитор", monitor ?: "Не подключен", monitor != null)
                    StatusRow("Режим рабочего стола", if (flags) "Включен" else "Выключен", flags) {
                        if (!flags && canWrite) Pill("Включить", accent = true) { Sys.enableFlags(this@MainActivity); flags = Sys.flagsOn(this@MainActivity) }
                    }
                    // "On" in Android's settings is not the same as actually running: check the live service too.
                    val live = service && running
                    StatusRow("Служба панели задач", if (live) "Запущена" else if (service) "Включена, но не запущена" else "Выключена", live) {
                        if (!live) Pill(if (service && canWrite) "Перезапустить" else if (canWrite) "Запустить" else "Открыть настройки", accent = true) {
                            when {
                                service && canWrite -> Sys.ensureServiceBound(this@MainActivity)
                                canWrite -> Sys.enableService(this@MainActivity)
                                else -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            }
                        }
                    }
                    StatusRow("Оконный помощник", if (helper) "Запущен" else if (Adb.working) "Запуск…" else "Не запущен", helper) {
                        if (!helper && !Adb.working) Pill("Запустить", accent = true) { Adb.start(this@MainActivity) }
                    }
                    if (!helper) {
                        Label(
                            "Помощник перемещает, изменяет размеры и закрывает окна, удерживая мышь на мониторе. HyperDesk запускает его через " +
                                " беспроводную отладку телефона, поэтому компьютер не требуется. Требуется Wi-Fi и однократное сопряжение.",
                            13.sp, C.dim, maxLines = 6,
                        )
                    }
                    if (Adb.status.isNotEmpty() && !helper) Label(Adb.status, 13.sp, C.accent, maxLines = 4)
                    if (!helper && (showPair || Adb.pairingPort > 0)) {
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFF0B0C0E)).padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Label("Однократное сопряжение", 14.sp, C.text, FontWeight.Medium)
                            Label(
                                "1. Откройте «Параметры разработчика» → «Беспроводная отладка» → «Сопряжение устройства кодом сопряжения» и оставьте это диалоговое окно открытым. " +
                                    "(используйте разделение экрана, плавающее окно или другой дисплей).\n2. Введите сюда шестизначный код. Порт заполнится автоматически.",
                                13.sp, C.dim, maxLines = 8,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Field(code, "Код сопряжения", Modifier.weight(1f)) { code = it.filter(Char::isDigit).take(6) }
                                Field(port, "Порт", Modifier.width(110.dp)) { port = it.filter(Char::isDigit).take(5) }
                                Pill("Сопряжение", accent = code.length == 6 && port.isNotEmpty()) {
                                    val p = port.toIntOrNull()
                                    if (code.length == 6 && p != null) Adb.pair(this@MainActivity, p, code)
                                }
                            }
                            Pill("Открыть параметры разработчика") {
                                try { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                            }
                        }
                    } else if (!helper) {
                        Pill("Сопряжение с беспроводной отладкой") { showPair = true }
                    }
                    val incomplete = !canWrite || !flags || !(service && running) || !helper
                    if (incomplete && Prefs.paired && !Adb.working) {
                        Pill("Завершить настройку", accent = true) { Adb.provision(this@MainActivity) }
                    } else if (!canWrite && !Prefs.paired) {
                        Label("HyperDesk еще не настроен. Руководство по настройке состоит из трех этапов без использования компьютера.", 13.sp, C.dim, maxLines = 4)
                        Pill("Открыть руководство по настройке", accent = true) { showGuide = true }
                    }
                }

                Card("Обои") {
                    val previews = remember { Wallpaper.names.indices.map { Wallpaper.render(480, 200, it).asImageBitmap() } }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Wallpaper.names.forEachIndexed { i, name ->
                            val sel = wallpaper == i
                            val shape = RoundedCornerShape(12.dp)
                            Column(
                                Modifier.weight(1f).mouseClick {
                                    wallpaper = i
                                    Prefs.wallpaper = i
                                    DeskService.instance?.desk?.decor?.reloadWallpaper()
                                },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Image(
                                    previews[i], name,
                                    Modifier.fillMaxWidth().aspectRatio(2.4f).clip(shape).border(2.dp, if (sel) C.accent else C.stroke, shape),
                                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                                )
                                Label(name, 12.sp, if (sel) C.text else C.dim, if (sel) FontWeight.Medium else FontWeight.Normal)
                            }
                        }
                    }
                }

                Card("Дисплей") {
                    Label("Размер интерфейса на мониторе", 15.sp, C.text)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (v in listOf(85, 100, 115, 130, 150)) {
                            Pill("$v%", accent = scale == v) {
                                scale = v
                                Prefs.scale = v
                                DeskService.instance?.desk?.applyScale()
                            }
                        }
                    }
                    Label("Чем больше размер, тем больше текст и элементы управления в каждом приложении на мониторе. Требуется оконный помощник.", 13.sp, C.dim, maxLines = 3)
                }

                Card("Телефон в качестве тачпада") {
                    Label("Используйте экран телефона в качестве сенсорной панели и клавиатуры для монитора, когда мышь не подключена.", 13.sp, C.dim, maxLines = 4)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pill("Открыть тачпад", accent = true) { TouchpadActivity.open(this@MainActivity) }
                    }
                    Toggle("Открывать автоматически", "Когда подключен монитор и не найдена мышь.", autoTouchpad) {
                        autoTouchpad = it; Prefs.autoTouchpad = it
                    }
                    Toggle("Клавиатура по требованию", "Выбор текстового поля на мониторе вызывает клавиатуру на телефоне, если клавиатура не подключена.", autoKeyboard) {
                        autoKeyboard = it; Prefs.autoKeyboard = it
                    }
                }

                Card("Внешний вид") {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        val shape = RoundedCornerShape(12.dp)
                        Box(Modifier.width(150.dp).aspectRatio(2.4f).clip(shape).background(C.field).border(2.dp, if (wallpaper == -1) C.accent else C.stroke, shape)
                            .mouseClick { if (photoPreview != null && wallpaper != -1) { wallpaper = -1; Prefs.wallpaper = -1; DeskService.instance?.desk?.decor?.reloadWallpaper() } else pickPhoto.launch("image/*") },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (photoPreview != null) Image(photoPreview, null, Modifier.fillMaxSize(), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                            else Label("Ваше изображение", 12.sp, C.dim)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Label("Используйте ваще изображение в качестве обоев", 15.sp, C.text, maxLines = 3)
                            Pill(if (photoPreview != null) "Выбрать другое" else "Выбрать изображ.") { pickPhoto.launch("image/*") }
                        }
                    }
                    Label("Акцентный цвет", 15.sp, C.text)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        C.accents.forEach { a ->
                            val sel = accent == a
                            Box(
                                Modifier.size(34.dp).clip(CircleShape).background(Color(a)).border(3.dp, if (sel) Color.White else Color.Transparent, CircleShape)
                                    .mouseClick {
                                        accent = a
                                        Prefs.accent = a
                                        C.load()
                                        DeskService.instance?.desk?.decor?.reloadWallpaper()
                                    },
                            )
                        }
                    }
                    Toggle("Панель задач слева", "Кнопка «Пуск» и приложения расположены слева, а не посередине.", taskbarLeft) {
                        taskbarLeft = it; Prefs.taskbarLeft = it
                        DeskService.instance?.desk?.taskbarLeft = it
                    }
                }

                Card("Поведение при подключении") {
                    Toggle("Режим «Не беспокоить»", "Отключает звук телефона при подключении монитора и включает при отключении", dockDnd) {
                        dockDnd = it; Prefs.dockDnd = it
                        DeskService.instance?.desk?.applyDockDnd()
                    }
                    Toggle("Всплывающие уведомления", "Карточка в правом верхнем углу при получении и список в быстрых настройках", notifications) {
                        notifications = it; Prefs.notifications = it
                    }
                    Toggle("Держать указатель на мониторе", "Подключайте внешние мыши и тачпады при подключенном мониторе.", autoMouse) {
                        autoMouse = it; Prefs.autoMouse = it
                        ShellClient.request("mouse", if (it) Sys.monitor(this@MainActivity)?.displayId ?: -1 else -1)
                    }
                    Toggle("Выключение экрана телефона", "Монитор остается включенным. Нажмите кнопку питания, чтобы включить экран телефона.", panelOff) {
                        panelOff = it; Prefs.panelOff = it
                    }
                }

                Card("Сочетания клавиш") {
                    Shortcut("Meta", "Открыть или закрыть меню «Пуск»")
                    Shortcut("Alt + Tab", "Переключение между окнами")
                    Shortcut("Meta + 1 … 9", "Открыть или переключить окно")
                    Shortcut("Meta + ← / →", "Закрепить окно слева или справа")
                    Shortcut("Meta + ↑ / ↓", "Развернуть / свернуть")
                    Shortcut("Meta + F  or  F11", "Полноэкранный режим для текущего окна")
                    Shortcut("Meta + D", "Показать рабочий стол")
                    Shortcut("Meta + A", "Быстрые настройки")
                    Shortcut("Meta + Shift + S", "Скриншот")
                    Shortcut("Alt + F4", "Закрыть окно")
                }

                Card("Мышь") {
                    Shortcut("Перетаcкивание за заголовок", "Перемещение: к краю или углу для закрепления, к верхней границе для развертывания на весь экран")
                    Shortcut("Двойной клик по заголовку", "Развернуть или восстановить")
                    Shortcut("Перетаскивание границ", "Изменение размера")
                    Shortcut("Клик правой кнопкой по заголовку", "Меню со всеми вариантами отображения окна")
                    Shortcut("Клик правой кнопкой по значку", "Параметры окна и закрепления")
                    Shortcut("Клик средней кнопкойпо значку", "Закрыть окно приложения")
                }

                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Label("HyperDesk ${BuildConfig.VERSION_NAME}", 12.sp, C.dim, modifier = Modifier.weight(1f))
                    HoverBox(Modifier.height(30.dp), onClick = {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/${BuildConfig.REPO}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        } catch (_: Exception) {}
                    }) { Label("github.com/${BuildConfig.REPO}", 12.sp, C.dim, modifier = Modifier.padding(horizontal = 8.dp)) }
                }
            }
        }
    }

    // ---------------------------------------------------------------- first-run setup guide

    @Composable
    private fun SetupGuide() {
        var step by remember { mutableStateOf(0) }
        var canWrite by remember { mutableStateOf(Sys.canWrite(this)) }
        var flags by remember { mutableStateOf(Sys.flagsOn(this)) }
        var service by remember { mutableStateOf(Sys.serviceOn(this) && DeskService.instance != null) }
        var helper by remember { mutableStateOf(ShellClient.connected) }
        var monitor by remember { mutableStateOf(Sys.monitor(this) != null) }
        var devOptions by remember { mutableStateOf(Sys.devOptionsOn(this)) }
        var wifi by remember { mutableStateOf(Sys.wifiConnected(this)) }
        var wireless by remember { mutableStateOf(Adb.wirelessOn(this)) }
        var paired by remember { mutableStateOf(Prefs.paired) }
        var code by remember { mutableStateOf("") }
        var port by remember { mutableStateOf("") }
        var manual by remember { mutableStateOf(false) }
        var computer by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            while (true) {
                canWrite = Sys.canWrite(this@MainActivity)
                flags = Sys.flagsOn(this@MainActivity)
                service = Sys.serviceOn(this@MainActivity) && DeskService.instance != null
                helper = ShellClient.connected
                monitor = Sys.monitor(this@MainActivity) != null
                devOptions = Sys.devOptionsOn(this@MainActivity)
                wifi = Sys.wifiConnected(this@MainActivity)
                wireless = Adb.wirelessOn(this@MainActivity)
                paired = Prefs.paired
                delay(700)
            }
        }
        LaunchedEffect(Adb.pairingPort) { if (Adb.pairingPort > 0) port = Adb.pairingPort.toString() }

        val all = canWrite && flags && service && helper
        val titles = listOf("Добро пожаловать", "Беспроводная отладка", "Сопряжение", "Завершение")
        val done = listOf(true, (devOptions && wireless) || paired || all, paired || all, all)
        fun finish() { Prefs.onboarded = true; showGuide = false }
        // Pairing succeeded (here or from the notification): move on to the last step by itself.
        LaunchedEffect(paired) { if (paired && step == 2) step = 3 }

        Box(Modifier.fillMaxSize().background(Color(0xFF0D0F12)).systemBarsPadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxSize().padding(22.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    titles.indices.forEach { i ->
                        Box(
                            Modifier.weight(1f).height(4.dp).clip(CircleShape)
                                .background(if (i == step) C.accent else if (i < step && done[i]) C.ok else if (i < step) C.dim else C.field),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Label("Шаг ${step + 1} из ${titles.size}", 12.sp, C.dim, modifier = Modifier.weight(1f))
                    HoverBox(Modifier.height(30.dp), onClick = { finish() }) { Label("Пропустить настройку", 12.sp, C.dim, modifier = Modifier.padding(horizontal = 8.dp)) }
                }
                Spacer(Modifier.height(18.dp))

                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    when (step) {
                        0 -> {
                            GuideTitle("Добро пожаловать в HyperDesk", "Превращает внешний монитор в рабочий стол: окна, которые можно перемещать и изменять размер, панель задач, меню «Пуск» и сочетания клавиш.")
                            GuideCard {
                                Bullet("Монитор, подключенный к порту USB-C телефона напрямую или через док-станцию.")
                                Bullet("Мышь и клавиатура не обязательны. Без них телефон становится тачпадом и клавиатурой.")
                                Bullet("Wi-Fi, для настройки и после каждой перезагрузки телефона. Компьютер не нужен.")
                            }
                            Label("Настройка состоит из трех коротких шагов, и все это на этом телефоне: включите беспроводную отладку, введите код сопряжения, а HyperDesk сделает все остальное.", 14.sp, C.dim, maxLines = 6)
                        }
                        1 -> {
                            GuideTitle("Включите беспроводную отладку", "HyperDesk настраивается через собственное отладочное соединение телефона. Информация не покидает телефон.")
                            GuideCard {
                                GuideStatus(devOptions, "Параметры разработчика разблокированы", "Параметры разработчика заблокированы")
                                if (!devOptions) {
                                    Label("Откройте «О телефоне» и семь раз нажмите «Версия ОС».", 13.sp, C.dim, maxLines = 4)
                                    Pill("Открыть «О телефоне»", accent = true) { Sys.open(this@MainActivity, Settings.ACTION_DEVICE_INFO_SETTINGS) }
                                }
                                GuideStatus(wifi, "Wi-Fi подключен", "Wi-Fi не подключен")
                                if (!wifi) Pill("Открыть настройки Wi-Fi") { Sys.open(this@MainActivity, Settings.ACTION_WIFI_SETTINGS) }
                                GuideStatus(wireless, "Беспроводная отладка включена", "Беспроводная отладка отключена")
                                if (!wireless && devOptions) {
                                    Label("В настройках разработчика включите «Беспроводную отладку» и разрешите ее для этой сети.", 13.sp, C.dim, maxLines = 4)
                                    Pill("Открыть параметры разработчика", accent = true) { Sys.open(this@MainActivity, Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) }
                                }
                            }
                            if (paired) Label("Уже сопряжено, поэтому HyperDesk теперь может самостоятельно включать беспроводную отладку.", 13.sp, C.dim, maxLines = 3)
                        }
                        2 -> {
                            GuideTitle("Выполните сопряжение HyperDesk с телефоном", "Шестизначный код, вводится один раз. Вам не нужно делать это снова.")
                            GuideStatus(paired, "Сопряжено", if (Adb.working) "Сопряжение…" else "Не сопряжено")
                            if (!paired) {
                                GuideCard {
                                    Bullet("Нажмите кнопку ниже. Откроются параметры разработчика, и появится уведомление HyperDesk.")
                                    Bullet("Откройте Беспроводную отладку → «Сопряжение устройства с помощью кода сопряжения».")
                                    Bullet("Опустите панель уведомлений и введите код в HyperDesk. Держите диалог сопряжения открытым, пока вы это делаете.")
                                    Pill("Начать сопряжение", accent = true) { startPairing() }
                                }
                                if (Adb.status.isNotEmpty()) Label(Adb.status, 13.sp, C.accent, maxLines = 4)
                                HoverBox(Modifier.height(34.dp), onClick = { manual = !manual }) {
                                    Label(if (manual) "Скрыть" else "Или введите код здесь", 13.sp, C.dim, modifier = Modifier.padding(horizontal = 8.dp))
                                }
                                if (manual) GuideCard {
                                    Label("Диалоговое окно сопряжения должно оставаться видимым на разделенном экране или в плавающем окне. Порт заполнится автоматически.", 13.sp, C.dim, maxLines = 4)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Field(code, "Код сопряжения", Modifier.weight(1f)) { code = it.filter(Char::isDigit).take(6) }
                                        Field(port, "Порт", Modifier.width(110.dp)) { port = it.filter(Char::isDigit).take(5) }
                                        Pill("Сопряжение", accent = code.length == 6 && port.isNotEmpty()) {
                                            val p = port.toIntOrNull()
                                            if (code.length == 6 && p != null) Adb.pair(this@MainActivity, p, code)
                                        }
                                    }
                                }
                                HoverBox(Modifier.height(34.dp), onClick = { computer = !computer }) {
                                    Label(if (computer) "Скрыть" else "Или используйте компьютер", 13.sp, C.dim, modifier = Modifier.padding(horizontal = 8.dp))
                                }
                                if (computer) GuideCard {
                                    Label("Подключите телефон к компьютеру по adb. HyperDesk сможет сам включить режим рабочего стола и панель задач. Оконный помощник запустится с помощью скрипта /start-helper.sh из репозитория HyperDesk.", 13.sp, C.dim, maxLines = 5)
                                    Code("adb shell pm grant dev.hyperdesk android.permission.WRITE_SECURE_SETTINGS")
                                }
                            }
                        }
                        else -> {
                            // Run the automatic part once on arriving here, if there is anything left to do.
                            LaunchedEffect(Unit) { if (!all && paired && !Adb.working) Adb.provision(this@MainActivity) }
                            GuideTitle(
                                if (all) "Всё настроено" else if (Adb.working) "Завершение" else "Почти готово",
                                if (all) "Подключите монитор и на нем появится рабочий стол."
                                else if (Adb.working) "Настройка HyperDesk. Это занимает несколько секунд."
                                else "Что-то не выполнено. Попробуйте еще раз или вернитесь на шаг назад.",
                            )
                            GuideCard {
                                val live = Adb.steps
                                if (live.isNotEmpty() && !all) {
                                    live.forEach { st -> GuideStatus(st.state == 2, st.label, st.label + if (st.state == 1) " …" else if (st.state == 3) " — failed" else "") }
                                } else {
                                    GuideStatus(canWrite, "Разрешение на изменение настроек", "Разрешение на изменение настроек — не дано")
                                    GuideStatus(flags, "Режим рабочего стола", "Режим рабочего стола — выключен")
                                    GuideStatus(service, "Служба панели задач", "Служба панели задач — не запущенна")
                                    GuideStatus(helper, "Оконный помощник", "Оконный помощник — не запущен")
                                }
                                GuideStatus(monitor, "Монитор подключен", "Монитор не подключен")
                            }
                            if (!all && !Adb.working) {
                                if (Adb.status.isNotEmpty()) Label(Adb.status, 13.sp, C.accent, maxLines = 5)
                                if (Adb.needsSecurityToggle) GuideCard {
                                    Label("Еще один переключатель на телефонах Xiaomi", 14.sp, C.text, FontWeight.Medium)
                                    Bullet("В настройках разработчика включите «Отладка по USB (настройки безопасности)». Телефон попросит войти в Mi аккаунт и подтвердить три предупреждения.")
                                    Pill("Открыть параметры разработчика") { Sys.open(this@MainActivity, Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) }
                                }
                                Pill(if (paired) "Попробовать еще раз" else "Вернуться к сопряжению", accent = true) {
                                    if (paired) Adb.provision(this@MainActivity) else step = 2
                                }
                            }
                            if (all) {
                                GuideCard {
                                    Label("Держать запущенным", 14.sp, C.text, FontWeight.Medium)
                                    Bullet("HyperOS закрывает приложения которые по его мнению бездействуют. Заблокируйте HyperDesk на экране недавних приложений и установите для него использование батареи на «Без ограничений».")
                                    Pill("Открыть настройки приложения HyperDesk") {
                                        try {
                                            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                        } catch (_: Exception) {}
                                    }
                                }
                                GuideCard {
                                    Label("Полезно знать", 14.sp, C.text, FontWeight.Medium)
                                    Bullet("Meta открывает меню пуск, Alt+Tab переключает окна, Meta+F полноэкранный режим.")
                                    Bullet("Перетащите заголовок окна к краю, чтобы привязать его; щелкните правой кнопкой мыши для выбора макета.")
                                    Bullet("Нет мыши? Телефон превращается в тачпад при подключении монитора.")
                                    Bullet("После перезагрузки телефона HyperDesk потребуется Wi-Fi, чтобы снова запустить оконного помощника")
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (step > 0) Pill("Назад") { step-- }
                    Spacer(Modifier.weight(1f))
                    val last = step == titles.size - 1
                    Pill(if (last) "Завершить" else if (done[step]) "Далее" else "Пропустить этот шаг", accent = last || done[step]) {
                        if (last) finish() else step++
                    }
                }
            }
        }
    }

    @Composable
    private fun GuideTitle(title: String, body: String) {
        Label(title, 26.sp, C.text, FontWeight.SemiBold, maxLines = 2)
        Label(body, 15.sp, C.dim, maxLines = 8)
    }

    @Composable
    private fun GuideCard(content: @Composable () -> Unit) {
        val shape = RoundedCornerShape(16.dp)
        Column(
            Modifier.fillMaxWidth().clip(shape).background(Color(0xFF16191E)).border(1.dp, C.stroke, shape).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) { content() }
    }

    @Composable
    private fun GuideStatus(ok: Boolean, yes: String, no: String) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(22.dp).clip(CircleShape).background(if (ok) C.ok else C.field), contentAlignment = Alignment.Center) {
                if (ok) androidx.compose.foundation.Canvas(Modifier.size(11.dp)) {
                    val w = size.width
                    val h = size.height
                    val st = 2.dp.toPx()
                    drawLine(Color.Black, androidx.compose.ui.geometry.Offset(0f, h * 0.55f), androidx.compose.ui.geometry.Offset(w * 0.38f, h * 0.9f), st, androidx.compose.ui.graphics.StrokeCap.Round)
                    drawLine(Color.Black, androidx.compose.ui.geometry.Offset(w * 0.38f, h * 0.9f), androidx.compose.ui.geometry.Offset(w, h * 0.1f), st, androidx.compose.ui.graphics.StrokeCap.Round)
                }
            }
            Spacer(Modifier.width(12.dp))
            Label(if (ok) yes else no, 15.sp, if (ok) C.text else C.dim, if (ok) FontWeight.Medium else FontWeight.Normal, maxLines = 2)
        }
    }

    @Composable
    private fun Bullet(text: String) {
        Row {
            Box(Modifier.padding(top = 8.dp).size(5.dp).clip(CircleShape).background(C.dim))
            Spacer(Modifier.width(12.dp))
            Label(text, 14.sp, C.text, maxLines = 6)
        }
    }

    @Composable
    private fun Card(title: String, content: @Composable () -> Unit) {
        val shape = RoundedCornerShape(18.dp)
        Column(
            Modifier.fillMaxWidth().clip(shape).background(Color(0xFF16191E)).border(1.dp, C.stroke, shape).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Label(title.uppercase(), 11.sp, C.dim, FontWeight.SemiBold)
            content()
        }
    }

    @Composable
    private fun Field(value: String, hint: String, modifier: Modifier, onChange: (String) -> Unit) {
        Box(modifier.clip(RoundedCornerShape(10.dp)).background(C.field).padding(horizontal = 12.dp, vertical = 11.dp)) {
            if (value.isEmpty()) Label(hint, 14.sp, C.dim)
            BasicTextField(
                value, onChange, Modifier.fillMaxWidth(), singleLine = true,
                textStyle = TextStyle(color = C.text, fontSize = 14.sp, fontFamily = FontFamily.Monospace),
                cursorBrush = SolidColor(C.accent), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        }
    }

    @Composable
    private fun StatusRow(title: String, value: String, ok: Boolean, action: (@Composable () -> Unit)? = null) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(if (ok) C.ok else C.dim))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Label(title, 15.sp, C.text)
                Label(value, 13.sp, C.dim)
            }
            action?.invoke()
        }
    }

    @Composable
    private fun Toggle(title: String, detail: String, value: Boolean, onChange: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth().mouseClick { onChange(!value) }, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Label(title, 15.sp, C.text)
                Label(detail, 13.sp, C.dim, maxLines = 3)
            }
            Spacer(Modifier.width(12.dp))
            val knob by animateDpAsState(if (value) 20.dp else 2.dp, label = "knob")
            Box(Modifier.size(44.dp, 26.dp).clip(CircleShape).background(if (value) C.accent else C.active)) {
                Box(Modifier.offset(x = knob, y = 2.dp).size(22.dp).clip(CircleShape).background(Color.White))
            }
        }
    }

    @Composable
    private fun Code(text: String) {
        SelectionContainer {
            androidx.compose.foundation.text.BasicText(
                text,
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0xFF0B0C0E)).padding(12.dp),
                TextStyle(color = C.text, fontSize = 12.sp, fontFamily = FontFamily.Monospace),
            )
        }
    }

    @Composable
    private fun Shortcut(keys: String, what: String) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(150.dp)) {
                Box(Modifier.clip(RoundedCornerShape(6.dp)).background(C.field).padding(horizontal = 8.dp, vertical = 4.dp)) {
                    Label(keys, 12.sp, C.text, FontWeight.Medium)
                }
            }
            Label(what, 14.sp, C.dim, maxLines = 2)
        }
    }
}
