package uz.daladaftari

import android.annotation.SuppressLint
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// Faqat shu ekranga tegishli. Umumiy Android bridge va IndexedDB ishlatilmaydi.
class PersonalActivity : ComponentActivity() {
    private val cancel = CancellationSignal()
    private var page: WebView? = null
    private var waiting = false
    private var granted = false
    private val vault by lazy { PersonalVault(noBackupFilesDir) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setRecentsScreenshotEnabled(false)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val view = page ?: return finish()
                view.evaluateJavascript("typeof backToList==='function' && backToList()") {
                    if (it != "true") finish()
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing || page != null) return
        if (granted) { openPage(); return }
        if (waiting) return
        val methods = BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        if (getSystemService(BiometricManager::class.java).canAuthenticate(methods) != BiometricManager.BIOMETRIC_SUCCESS) {
            fail("Telefon sozlamalarida ekran qulfini yoqing.")
            return
        }
        waiting = true
        BiometricPrompt.Builder(this)
            .setTitle("Shaxsiy bo‘lim")
            .setSubtitle("Barmoq izi yoki telefon ekran kodi bilan oching")
            .setAllowedAuthenticators(methods)
            .build().authenticate(cancel, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (isFinishing || isDestroyed) return
                    granted = true
                    if (lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED) openPage()
                }
                override fun onAuthenticationError(code: Int, message: CharSequence) {
                    if (!isFinishing && !isDestroyed) finish()
                }
            })
    }

    private fun fail(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        finish()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openPage() {
        if (page != null || !granted) return
        try {
            vault.open()
            val html = assets.open("personal.html").bufferedReader().use { it.readText() }
            val view = WebView(this)
            page = view
            view.isSaveEnabled = false
            view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            view.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            view.settings.apply {
                javaScriptEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = true
                cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
            }
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            }
            view.addJavascriptInterface(object {
                @JavascriptInterface fun read(): String = vault.read()
                @JavascriptInterface fun save(json: String): Boolean = vault.write(json)
                @JavascriptInterface fun lock() { runOnUiThread { finish() } }
            }, "Personal")
            val root = android.widget.FrameLayout(this)
            root.addView(view)
            ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
                val pad = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout())
                v.setPadding(pad.left, pad.top, pad.right, pad.bottom)
                insets
            }
            setContentView(root)
            view.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
        } catch (_: Exception) {
            fail("Shaxsiy bo‘limni ochib bo‘lmadi. Ma’lumotlar o‘zgartirilmadi.")
        }
    }

    override fun onPause() {
        if (page != null) {
            page?.visibility = View.INVISIBLE
            vault.close()
            finish()
        }
        super.onPause()
    }

    override fun onDestroy() {
        cancel.cancel()
        vault.close()
        page?.let { (it.parent as? android.view.ViewGroup)?.removeView(it); it.destroy() }
        page = null
        super.onDestroy()
    }
}

// Ekran qulfidan so‘ng Keystore faqat fayl kalitini ochish uchun ishlatiladi.
private class PersonalVault(dir: File) {
    private val alias = "dala.personal.v1"
    private val wrapped = AtomicFile(File(dir, "personal.key"))
    private val records = AtomicFile(File(dir, "personal.dat"))
    private var key: SecretKey? = null
    private var json: String? = null

    private fun encode(k: SecretKey, bytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, k)
        require(cipher.iv.size == 12)
        return cipher.iv + cipher.doFinal(bytes)
    }

    private fun decode(k: SecretKey, blob: ByteArray): ByteArray {
        require(blob.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, blob, 0, 12))
        return cipher.doFinal(blob, 12, blob.size - 12)
    }

    private fun put(file: AtomicFile, data: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(data)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        check(file.readFully().contentEquals(data))
    }

    @Synchronized fun open() {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val exists = wrapped.baseFile.exists()
        check(exists || !records.baseFile.exists())
        val master = if (store.containsAlias(alias)) store.getKey(alias, null) as SecretKey else {
            check(!exists)
            KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setUserAuthenticationRequired(true)
                    .setUserAuthenticationParameters(60, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                    .build())
            }.generateKey()
        }
        val k = if (exists) SecretKeySpec(decode(master, wrapped.readFully()), "AES") else {
            val fresh = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            put(wrapped, encode(master, fresh.encoded))
            fresh
        }
        val data = if (records.baseFile.exists()) decode(k, records.readFully()).decodeToString() else "[]"
        JSONArray(data)
        key = k
        json = data
    }

    @Synchronized fun read(): String = json ?: ""
    @Synchronized fun write(value: String): Boolean {
        val k = key ?: return false
        return try {
            JSONArray(value)
            put(records, encode(k, value.encodeToByteArray()))
            json = value
            true
        } catch (_: Exception) { false }
    }
    @Synchronized fun close() { key = null; json = null }
}
