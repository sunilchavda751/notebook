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

    // page-ready flag so evaluateJavascript runs after load
    private var pageLoaded = false

    private fun isGuest() = prefs.getBoolean("is_guest", false)
    private fun setGuest(v: Boolean) = prefs.edit().putBoolean("is_guest", v).apply()

    /** first install / version change + not logged-in + not guest => show popup */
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

        // Position the login badge next to the count input
        @JavascriptInterface
        fun placeBadgeAt(leftCss: Float, centerYCss: Float) {
            // leftCss = x where badge's LEFT should sit (CSS px)
            // centerYCss = vertical center of target (CSS px)
            runOnUiThread {
                val s = resources.displayMetrics.density // CSS px -> Android px
                badge.measure(0, 0)
                val halfH = badge.measuredHeight / 2f
                badge.translationX = leftCss * s
                badge.translationY = centerYCss * s - halfH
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

        // WebView setup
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
                // inject follower JS each load
                injectBadgeFollowerJs()
                // and try restoring data if logged-in
                if (auth.currentUser != null) smartSync()
            }
        }

        // bridge must be added before loadUrl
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
        if (shouldShowGate()) showLoginDialog()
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
        smartSync()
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
                            cloudHasData -> writeLocalThenRefresh(cloud) // pull
                            !cloudHasData && localHasData -> pushJsonToCloud(local) // push
                            else -> Log.d("SYNC","ACTION: NONE (both empty)")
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

    // ---------- Inject JS that keeps the badge next to the count input ----------
    private fun injectBadgeFollowerJs() {
        val js = """
            (function(){
              function pick(){
                // change selector if your count box has a different id/name/class
                return document.getElementById('entryNo')
                       || document.querySelector('#entryNo, input#entryNo, input[name="entryNo"], .entry-no input');
              }
              function upd(){
                var el = pick();
                if(!el || !window.Android || !Android.placeBadgeAt) return;
                var r = el.getBoundingClientRect();
                var x = r.right + 6;             // to the right of the box
                var y = r.top + (r.height/2);    // vertically centered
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
        runWhenPageReady { webView.evaluateJavascript(js, null) }
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}