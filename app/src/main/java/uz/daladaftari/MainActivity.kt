package uz.daladaftari

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.provider.ContactsContract
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import java.io.File

class MainActivity : ComponentActivity() {

    lateinit var web: WebView
    private lateinit var bridge: Bridge
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private var camUri: Uri? = null
    private var geoPending: Pair<String, GeolocationPermissions.Callback>? = null

    private fun deliver(uris: Array<Uri>?) {
        fileCb?.onReceiveValue(uris)
        fileCb = null
    }

    private val pickImages =
        registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { list ->
            deliver(if (list.isEmpty()) null else list.toTypedArray())
        }
    private val pickOne =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            deliver(uri?.let { arrayOf(it) })
        }
    private val takePhoto =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
            val u = camUri
            deliver(if (ok && u != null) arrayOf(u) else null)
        }
    private val locPerm =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            val granted = res.values.any { it }
            geoPending?.let { (origin, cb) -> cb.invoke(origin, granted, false) }
            geoPending = null
        }
    private var permCb: ((Boolean) -> Unit)? = null
    private val multiPerm =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            permCb?.invoke(res.values.all { it })
            permCb = null
        }

    /** Telefon kitobidan raqam tanlash (READ_CONTACTS ruxsatisiz — tanlangan bitta raqamga vaqtinchalik ruxsat). */
    private var contactCb: ((String, String) -> Unit)? = null
    private val pickContact =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            var name = ""
            var num = ""
            res.data?.data?.let { u ->
                try {
                    contentResolver.query(u, arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) { num = c.getString(0) ?: ""; name = c.getString(1) ?: "" }
                    }
                } catch (_: Exception) {}
            }
            contactCb?.invoke(name, num)
            contactCb = null
        }

    fun pickPhone(cb: (String, String) -> Unit) {
        contactCb = cb
        try { pickContact.launch(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI)) }
        catch (_: Exception) { contactCb = null; cb("", "") }
    }

    fun askPerms(perms: Array<String>, cb: (Boolean) -> Unit) {
        permCb = cb
        multiPerm.launch(perms)
    }

    val micPerm =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            bridge.onMicPermission(granted)
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

        // Holat paneli (tepada, brend rangida) + WebView + pastki panel
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val top = View(this).apply { setBackgroundColor(getColor(R.color.brand)) }
        val bottom = View(this).apply { setBackgroundColor(getColor(R.color.navbg)) }
        web = WebView(this).apply { setBackgroundColor(getColor(R.color.navbg)) }
        root.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0))
        root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0))
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            top.layoutParams = top.layoutParams.apply { height = bars.top }
            bottom.layoutParams = bottom.layoutParams.apply { height = maxOf(bars.bottom, ime.bottom) }
            root.setPadding(bars.left, 0, bars.right, 0)
            top.requestLayout(); bottom.requestLayout()
            insets
        }
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = !night
        }

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            setGeolocationEnabled(true)
            textZoom = 100
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.url.host == APP_HOST) return false
                // Tashqi havolalar (xarita va h.k.) — tashqi ilovada ochiladi
                try { startActivity(Intent(Intent.ACTION_VIEW, request.url)) } catch (_: Exception) {}
                return true
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            // Ilova ichida ovoz yozish (getUserMedia) uchun mikrofon ruxsati
            override fun onPermissionRequest(request: PermissionRequest) {
                val mic = PermissionRequest.RESOURCE_AUDIO_CAPTURE
                if (request.origin.host != APP_HOST || !request.resources.contains(mic)) { request.deny(); return }
                if (hasPerm(Manifest.permission.RECORD_AUDIO)) request.grant(arrayOf(mic))
                else askPerms(arrayOf(Manifest.permission.RECORD_AUDIO)) { ok -> if (ok) request.grant(arrayOf(mic)) else request.deny() }
            }

            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                if (hasPerm(Manifest.permission.ACCESS_FINE_LOCATION) || hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)) {
                    callback.invoke(origin, true, false)
                } else {
                    geoPending = origin to callback
                    locPerm.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                }
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = callback
                val accept = params.acceptTypes.joinToString(",")
                try {
                    when {
                        params.isCaptureEnabled -> {
                            val dir = File(cacheDir, "camera").apply { mkdirs() }
                            val f = File(dir, "IMG_${System.currentTimeMillis()}.jpg")
                            val u = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", f)
                            camUri = u
                            takePhoto.launch(u)
                        }
                        accept.contains("image") ->
                            if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) pickImages.launch("image/*")
                            else pickOne.launch("image/*")
                        else -> pickOne.launch("*/*")
                    }
                } catch (_: Exception) {
                    deliver(null)
                }
                return true
            }
        }

        bridge = Bridge(this)
        pushShareShortcut()
        web.addJavascriptInterface(bridge, "Android")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.dalaBack?window.dalaBack():false") { r ->
                    if (r != "true") finish()
                }
            }
        })

        if (savedInstanceState == null) web.loadUrl("https://$APP_HOST/assets/index.html")
        else web.restoreState(savedInstanceState)
        handleShare(intent)
        handleOpen(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
        handleOpen(intent)
    }

    /** Ulashish oynasining yuqori qatorida "Dala daftari" chiqishi uchun (Sharing Shortcuts). */
    private fun pushShareShortcut() {
        try {
            val sc = ShortcutInfoCompat.Builder(this, "dala_share")
                .setShortLabel("Dala daftari")
                .setLongLabel("Dala daftariga qo'shish")
                .setLongLived(true)
                .setIcon(IconCompat.createWithResource(this, R.mipmap.ic_launcher))
                .setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW))
                .setCategories(setOf("uz.daladaftari.category.SHARE"))
                .build()
            ShortcutManagerCompat.pushDynamicShortcut(this, sc)
        } catch (_: Exception) {}
    }

    /** Bildirishnoma bosilganda — shu obyektni ochish. */
    private fun handleOpen(i: Intent?) {
        val id = i?.getStringExtra("openRec") ?: return
        i.removeExtra("openRec")
        bridge.openFromNotif(id)
    }

    /** Telegram va boshqa ilovalardan "Ulashish" orqali kelgan matn, rasm va audioni qabul qiladi. */
    private fun handleShare(i: Intent?) {
        if (i != null && i.action == Intent.ACTION_VIEW && i.data?.scheme == "geo") {
            val g = i.data.toString()
            i.action = null
            bridge.receiveShare(g, emptyList())
            return
        }
        if (i == null || (i.action != Intent.ACTION_SEND && i.action != Intent.ACTION_SEND_MULTIPLE)) return
        val text = listOfNotNull(
            i.getStringExtra(Intent.EXTRA_SUBJECT),
            i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        ).filter { it.isNotBlank() }.joinToString("\n")
        val uris = ArrayList<Uri>()
        if (i.action == Intent.ACTION_SEND) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)?.let { uris += it }
        else i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)?.let { uris += it }
        i.action = null
        bridge.receiveShare(text, uris)
    }

    override fun onResume() {
        super.onResume()
        // Ilovaga qaytilganda (masalan, qo'ng'iroqdan keyin) yangi suhbatlarni biriktirish
        if (::web.isInitialized) web.evaluateJavascript("window.onAppResume&&window.onAppResume()", null)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onDestroy() {
        bridge.release()
        web.destroy()
        super.onDestroy()
    }

    fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    companion object {
        const val APP_HOST = "appassets.androidplatform.net"
    }
}
