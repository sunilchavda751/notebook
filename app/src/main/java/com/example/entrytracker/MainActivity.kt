package com.example.entrytracker

import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.firebase.FirebaseApp
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.ktx.userProfileChangeRequest
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var badge: TextView

    private val auth by lazy { FirebaseAuth.getInstance() }
    private val db by lazy { Firebase.firestore }
    private val prefs by lazy { getSharedPreferences("auth_pref", MODE_PRIVATE) }

    // ---- page ready flag (so evaluateJavascript runs after load) ----
    private var pageLoaded = false

    private fun isGuest() = prefs.getBoolean("is_guest", false)
    private fun setGuest(v: Boolean) = prefs.edit().putBoolean("is_guest", v).apply()

    private fun shouldShowGate(): Boolean {
        val saved = prefs.getLong("last_version", -1L)
        val now = try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
        } catch (_: Exception) { 1L }
        if (saved != now) prefs.edit().putLong("last_version", now).apply()
        return (auth.currentUser == null && !isGuest())
    }

    // ---------- JS bridge (page → Android) ----------
    inner class JsBridge {
        @JavascriptInterface
        fun onEntriesChanged(json: String) {
            val u = auth.currentUser ?: return
            Log.d("SYNC", "onEntriesChanged len=${json.length}")
            val payload = hashMapOf("entriesData" to json, "updatedAt" to Timestamp.now())
            db.collection("users").document(u.uid)
                .set(payload)
                .addOnSuccessListener {
                    Toast.makeText(this@MainActivity, "Cloud saved", Toast.LENGTH_SHORT).show()
                }
                .addOnFailureListener { e ->
                    Log.e("SYNC", "push fail", e)
                    Toast.makeText(this@MainActivity, "Cloud save failed", Toast.LENGTH_SHORT).show()
                }
        }
    }

    // Helper: run a JS block only after WebView is loaded
    private fun runWhenPageReady(block: () -> Unit) {
        if (pageLoaded) block() else webView.postDelayed({ runWhenPageReady(block) }, 150)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FirebaseApp.initializeApp(this)

        setContentView(R.layout.activity_main)
        webView = findViewById(R.id.webView)
        badge  = findViewById(R.id.loginBadge)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            allowFileAccessFromFileURLs = true
            allowUniversalAccessFromFileURLs = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pageLoaded = true
                // When page becomes ready and user is logged in, pull from cloud
                if (auth.currentUser != null) smartSync()
            }
        }

        webView.addJavascriptInterface(JsBridge(), "Android")
        webView.loadUrl("file:///android_asset/index.html")

        // badge: tap to login, long-press to logout
        badge.setOnClickListener {
            if (auth.currentUser == null) showLoginDialog()
            else Toast.makeText(this, "Already logged in", Toast.LENGTH_SHORT).show()
        }
        badge.setOnLongClickListener {
            if (auth.currentUser != null) {
                auth.signOut()
                setGuest(false)
                updateBadge()
                Toast.makeText(this, "Signed out", Toast.LENGTH_SHORT).show()
            }
            true
        }

        updateBadge()

        if (shouldShowGate()) {
            showLoginDialog()
        }
    }

    override fun onResume() {
        super.onResume()
        if (auth.currentUser != null) smartSync()
    }

    // ---------- Login ----------
    private fun showLoginDialog() {
        val v = layoutInflater.inflate(R.layout.dialog_email_login, null)
        val dlg = AlertDialog.Builder(this).setView(v).setCancelable(false).create()

        v.findViewById<android.widget.Button>(R.id.btnGuest).setOnClickListener {
            setGuest(true); updateBadge(); dlg.dismiss()
        }

        v.findViewById<android.widget.Button>(R.id.btnLogin).setOnClickListener {
            val email = v.findViewById<android.widget.EditText>(R.id.etEmail).text.toString().trim()
            val pass  = v.findViewById<android.widget.EditText>(R.id.etPass).text.toString().trim()
            if (email.isEmpty() || pass.length < 6) {
                Toast.makeText(this, "Valid email & 6+ char password required", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            auth.signInWithEmailAndPassword(email, pass).addOnCompleteListener { t ->
                if (t.isSuccessful) {
                    setGuest(false); onLoginSuccess(); dlg.dismiss()
                } else {
                    auth.createUserWithEmailAndPassword(email, pass).addOnCompleteListener { c ->
                        if (c.isSuccessful) {
                            setGuest(false)
                            auth.currentUser?.updateProfile(
                                userProfileChangeRequest { displayName = email.substringBefore("@") }
                            )
                            onLoginSuccess(); dlg.dismiss()
                        } else {
                            val msg = c.exception?.localizedMessage ?: "Auth failed"
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }.addOnFailureListener { e ->
                Toast.makeText(this, e.localizedMessage ?: "Sign-in failed", Toast.LENGTH_LONG).show()
            }
        }

        dlg.show()
    }

    private fun onLoginSuccess() {
        Toast.makeText(this, "Signed in", Toast.LENGTH_SHORT).show()
        updateBadge()
        // IMPORTANT: pull first; only push if cloud is empty but local has data
        smartSync()
    }

    private fun updateBadge() {
        badge.text = if (auth.currentUser != null) getString(R.string.logged_in) else getString(R.string.guest)
    }

    // ---------- SMART SYNC (fixes your issue) ----------
    /**
     * 1) Read cloud.
     * 2) Read local.
     * 3) If cloud has data -> write it to local (restore).
     *    Else if cloud empty AND local has data -> push local to cloud.
     */
    private fun smartSync() {
        val u = auth.currentUser ?: return
        db.collection("users").document(u.uid).get()
            .addOnSuccessListener { snap ->
                val cloud = snap.getString("entriesData") ?: ""
                val cloudHasData = cloud.trim().isNotEmpty() && cloud.trim() != "[]"
                Log.d("SYNC","cloud len=${cloud.length} hasData=$cloudHasData")

                // read local now (after page ready)
                runWhenPageReady {
                    val js = "(function(){return localStorage.getItem('entriesData')||'[]';})()"
                    webView.evaluateJavascript(js) { raw ->
                        val local = raw?.trim()
                            ?.removePrefix("\"")?.removeSuffix("\"")
                            ?.replace("\\\\", "\\")?.replace("\\\"", "\"")
                            ?: "[]"
                        val localHasData = local.trim().isNotEmpty() && local.trim() != "[]"
                        Log.d("SYNC","local len=${local.length} hasData=$localHasData")

                        when {
                            cloudHasData -> {
                                // restore from cloud
                                writeLocalThenRefresh(cloud)
                                Log.d("SYNC","ACTION: PULL")
                            }
                            !cloudHasData && localHasData -> {
                                // publish local to cloud
                                pushJsonToCloud(local)
                                Log.d("SYNC","ACTION: PUSH")
                            }
                            else -> {
                                Log.d("SYNC","ACTION: NONE (both empty)")
                            }
                        }
                    }
                }
            }
            .addOnFailureListener { e -> Log.e("SYNC","smartSync cloud read fail", e) }
    }

    private fun writeLocalThenRefresh(json: String) {
        val jsSafe = json.replace("\\", "\\\\").replace("\"", "\\\"")
        val script = """
            (function(){
              localStorage.setItem('entriesData', "$jsSafe");
              if (window.refreshFromStorage) { refreshFromStorage(); }
              else { location.reload(); }
            })();
        """.trimIndent()
        runWhenPageReady { webView.evaluateJavascript(script, null) }
    }

    private fun pushJsonToCloud(json: String) {
        val u = auth.currentUser ?: return
        val payload = hashMapOf("entriesData" to json, "updatedAt" to Timestamp.now())
        db.collection("users").document(u.uid)
            .set(payload)
            .addOnSuccessListener { Log.d("SYNC", "pushed len=${json.length}") }
            .addOnFailureListener { e -> Log.e("SYNC", "push fail", e) }
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}