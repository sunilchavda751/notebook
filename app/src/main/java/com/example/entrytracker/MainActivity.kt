package com.example.entrytracker

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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

    private var pageLoaded = false

    private fun isGuest() = prefs.getBoolean("is_guest", false)
    private fun setGuest(v: Boolean) = prefs.edit().putBoolean("is_guest", v).apply()

    private fun isOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun shouldShowGate(): Boolean {
        val saved = prefs.getLong("last_version", -1L)
        val now = try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
        } catch (_: Exception) { 1L }
        if (saved != now) prefs.edit().putLong("last_version", now).apply()
        return (auth.currentUser == null && !isGuest())
    }

    // ---------- JS bridge ----------
    inner class JsBridge {
        @JavascriptInterface
        fun onEntriesChanged(json: String) {
            val u = auth.currentUser ?: return
            Log.d("AUTH/SYNC", "onEntriesChanged len=${json.length}")
            val payload = hashMapOf("entriesData" to json, "updatedAt" to Timestamp.now())
            db.collection("users").document(u.uid)
                .set(payload)
                .addOnSuccessListener { Log.d("AUTH/SYNC", "Cloud saved") }
                .addOnFailureListener { e -> Log.e("AUTH/SYNC", "push fail", e) }
        }

        @JavascriptInterface
        fun placeBadgeAt(leftCss: Float, centerYCss: Float) {
            runOnUiThread {
                val s = resources.displayMetrics.density
                badge.measure(0, 0)
                val halfH = badge.measuredHeight / 2f
                badge.translationX = leftCss * s
                badge.translationY = centerYCss * s - halfH
            }
        }
    }

    private fun runWhenPageReady(block: () -> Unit) {
        if (pageLoaded) block() else webView.postDelayed({ runWhenPageReady(block) }, 150)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FirebaseApp.initializeApp(this)

        val opts = FirebaseApp.getInstance().options
        Log.d("AUTH/CFG", "projectId=${opts.projectId}, appId=${opts.applicationId}, apiKey=${opts.apiKey}")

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
                super.onPageFinished(view, url)
                pageLoaded = true
                if (auth.currentUser != null) smartSync()
                injectBadgeFollowerJs()
            }
        }

        webView.addJavascriptInterface(JsBridge(), "Android")
        webView.loadUrl("file:///android_asset/index.html")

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
                showLoginDialog()
            }
            true
        }

        updateBadge()
        if (shouldShowGate()) showLoginDialog()
    }

    override fun onResume() {
        super.onResume()
        if (auth.currentUser != null) smartSync()
    }

    // ---------- Login dialog ----------
    private fun showLoginDialog() {
        val v = layoutInflater.inflate(R.layout.dialog_email_login, null)
        val dlg = AlertDialog.Builder(this).setView(v).setCancelable(false).create()

        val btnGuest = v.findViewById<android.widget.Button>(R.id.btnGuest)
        val btnLogin = v.findViewById<android.widget.Button>(R.id.btnLogin)
        val etEmail  = v.findViewById<android.widget.EditText>(R.id.etEmail)
        val etPass   = v.findViewById<android.widget.EditText>(R.id.etPass)

        fun setBusy(busy: Boolean, msg: String? = null) {
            btnLogin.isEnabled = !busy
            btnGuest.isEnabled = !busy
            btnLogin.text = msg ?: if (busy) "Signing in…" else "Sign in / Sign up"
        }

        btnGuest.setOnClickListener {
            setGuest(true)
            updateBadge()
            dlg.dismiss()
        }

        btnLogin.setOnClickListener {
            val email = etEmail.text.toString().trim()
            val pass  = etPass.text.toString().trim()
            if (email.isEmpty() || pass.length < 6) {
                Toast.makeText(this, "Valid email & 6+ char password required", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (!isOnline()) {
                Toast.makeText(this, "No internet connection", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }

            setBusy(true, "Signing in…")

            val handler = Handler(Looper.getMainLooper())
            val slowHint = Runnable { if (dlg.isShowing) btnLogin.text = "Still trying… slow network" }
            val hardTimeout = Runnable {
                setBusy(false)
                Toast.makeText(this, "Login timed out. Please try again.", Toast.LENGTH_LONG).show()
            }
            handler.postDelayed(slowHint, 8_000)     // slow hint after 8s
            handler.postDelayed(hardTimeout, 20_000) // hard timeout after 20s

            fun clearTimers() {
                handler.removeCallbacks(slowHint)
                handler.removeCallbacks(hardTimeout)
            }

            fun onDone(success: Boolean, message: String) {
                clearTimers()
                setBusy(false)
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                if (success) {
                    setGuest(false)
                    updateBadge()
                    dlg.dismiss()
                    smartSync()
                }
            }

            fun createAccount() {
                auth.createUserWithEmailAndPassword(email, pass)
                    .addOnCompleteListener { c ->
                        if (c.isSuccessful) {
                            auth.currentUser?.updateProfile(
                                userProfileChangeRequest { displayName = email.substringBefore("@") }
                            )
                            onDone(true, "Account created & signed in")
                        } else {
                            onDone(false, c.exception?.localizedMessage ?: "Sign up failed")
                        }
                    }
                    .addOnFailureListener { e -> onDone(false, e.localizedMessage ?: "Sign up failed") }
            }

            auth.signInWithEmailAndPassword(email, pass)
                .addOnCompleteListener { t ->
                    if (t.isSuccessful) {
                        onDone(true, "Signed in")
                    } else {
                        val msg = t.exception?.localizedMessage ?: "Sign-in failed"
                        val notFound = msg.contains("no user record", true) ||
                                msg.contains("doesn't exist", true) ||
                                msg.contains("does not exist", true)
                        if (notFound) createAccount() else onDone(false, msg)
                    }
                }
                .addOnFailureListener { e -> onDone(false, e.localizedMessage ?: "Sign-in failed") }
        }

        dlg.show()
    }

    private fun updateBadge() {
        badge.text = if (auth.currentUser != null) getString(R.string.logged_in) else getString(R.string.guest)
    }

    // ---------- SMART SYNC ----------
    private fun smartSync() {
        val u = auth.currentUser ?: return
        db.collection("users").document(u.uid).get()
            .addOnSuccessListener { snap ->
                val cloud = snap.getString("entriesData") ?: ""
                val cloudHasData = cloud.trim().isNotEmpty() && cloud.trim() != "[]"
                Log.d("SYNC","cloud len=${cloud.length} hasData=$cloudHasData")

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
                            cloudHasData -> writeLocalThenRefresh(cloud)
                            !cloudHasData && localHasData -> pushJsonToCloud(local)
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
              if (window.refreshFromStorage) { refreshFromStorage(); } else { location.reload(); }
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

    private fun injectBadgeFollowerJs() {
        val js = """
            (function(){
              function pick(){
                return document.getElementById('entryNo')
                    || document.querySelector('#entryNo, input#entryNo, input[name="entryNo"], .entry-no input');
              }
              function upd(){
                var el = pick();
                if(!el || !window.Android || !Android.placeBadgeAt) return;
                var r = el.getBoundingClientRect();
                var x = r.right + 6;
                var y = r.top + (r.height/2);
                Android.placeBadgeAt(x, y);
              }
              window.addEventListener('scroll', upd, {passive:true});
              window.addEventListener('resize', upd);
              document.addEventListener('click', upd, true);
              document.addEventListener('input', upd, true);
              setInterval(upd, 500);
              upd();
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}