package com.example.entrytracker

import android.annotation.SuppressLint
import android.os.Bundle
import android.util.Log
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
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

    private fun isGuest() = prefs.getBoolean("is_guest", false)
    private fun setGuest(v: Boolean) = prefs.edit().putBoolean("is_guest", v).apply()

    private fun shouldShowGate(): Boolean {
        val savedVer = prefs.getLong("last_version", -1L)
        val currentVer = try { packageManager.getPackageInfo(packageName, 0).longVersionCode } catch (_: Exception) { 1L }
        val changed = savedVer != currentVer
        if (changed) prefs.edit().putLong("last_version", currentVer).apply()
        // show gate only when not logged-in AND not already chosen guest
        return (auth.currentUser == null && !isGuest())
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FirebaseApp.initializeApp(this)

        setContentView(R.layout.activity_main)
        webView = findViewById(R.id.webView)
        badge = findViewById(R.id.loginBadge)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            allowFileAccessFromFileURLs = true
            allowUniversalAccessFromFileURLs = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = WebChromeClient()
        webView.loadUrl("file:///android_asset/index.html")

        // Tap badge to open login when not logged-in; long press to logout.
        badge.setOnClickListener {
            if (auth.currentUser == null && !isGuest()) {
                showLoginDialog()
            } else {
                Toast.makeText(this, if (auth.currentUser != null) "Already logged in" else "Guest mode", Toast.LENGTH_SHORT).show()
            }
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

        when {
            shouldShowGate() -> showLoginDialog()
            auth.currentUser != null -> pullCloudToLocal()
            else -> Unit // guest or not chosen → UI shows "Sign in" or "Guest" accordingly
        }
    }

    private fun showLoginDialog() {
        val v = layoutInflater.inflate(R.layout.dialog_email_login, null)
        val dlg = AlertDialog.Builder(this).setView(v).setCancelable(false).create()

        val btnGuest = v.findViewById<Button>(R.id.btnGuest)
        val btnLogin = v.findViewById<Button>(R.id.btnLogin)
        val etEmail  = v.findViewById<EditText>(R.id.etEmail)
        val etPass   = v.findViewById<EditText>(R.id.etPass)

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

            btnLogin.isEnabled = false
            btnGuest.isEnabled = false

            Log.d("AUTH", "Trying signInWithEmailAndPassword for $email")
            auth.signInWithEmailAndPassword(email, pass)
                .addOnCompleteListener { t ->
                    if (t.isSuccessful) {
                        Log.d("AUTH", "Sign-in success")
                        setGuest(false)
                        onLoginSuccess()
                        dlg.dismiss()
                    } else {
                        Log.w("AUTH", "Sign-in failed, trying create: ${t.exception?.message}")
                        auth.createUserWithEmailAndPassword(email, pass)
                            .addOnCompleteListener { c ->
                                if (c.isSuccessful) {
                                    Log.d("AUTH", "Account created + signed in")
                                    setGuest(false)
                                    val prof = userProfileChangeRequest { displayName = email.substringBefore("@") }
                                    auth.currentUser?.updateProfile(prof)
                                    onLoginSuccess()
                                    dlg.dismiss()
                                } else {
                                    val msg = c.exception?.localizedMessage ?: "Auth failed"
                                    Log.e("AUTH", "Create failed", c.exception)
                                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                                    btnLogin.isEnabled = true
                                    btnGuest.isEnabled = true
                                }
                            }
                    }
                }
                .addOnFailureListener { e ->
                    val msg = e.localizedMessage ?: "Sign-in failed"
                    Log.e("AUTH", "Sign-in error", e)
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    btnLogin.isEnabled = true
                    btnGuest.isEnabled = true
                }
        }

        dlg.show()
    }

    private fun onLoginSuccess() {
        Toast.makeText(this, "Signed in", Toast.LENGTH_SHORT).show()
        updateBadge()
        pushLocalToCloud()
        pullCloudToLocal()
    }

    private fun updateBadge() {
        when {
            auth.currentUser != null -> {
                badge.text = getString(R.string.logged_in)
                // optional: visually highlight some element in WebView when logged in
                webView.evaluateJavascript(
                    """(function(){var el=document.querySelector('#count'); if(el){ el.style.border='3px solid #22d3ee'; }})();"""
                , null)
            }
            isGuest() -> {
                badge.text = getString(R.string.guest)
                webView.evaluateJavascript(
                    """(function(){var el=document.querySelector('#count'); if(el){ el.style.border=''; }})();"""
                , null)
            }
            else -> {
                // neither logged nor guest chosen yet
                badge.text = getString(R.string.sign_in)
                webView.evaluateJavascript(
                    """(function(){var el=document.querySelector('#count'); if(el){ el.style.border=''; }})();"""
                , null)
            }
        }
    }

    // ====== Sync helpers ======
    private fun pushLocalToCloud() {
        val user = auth.currentUser ?: return
        webView.evaluateJavascript("(function(){return localStorage.getItem('entriesData')||''})()") { raw ->
            val unquoted = raw?.trim()?.removePrefix("\"")?.removeSuffix("\"")
                ?.replace("\\\\", "\\")?.replace("\\\"", "\"")
            val data = unquoted ?: ""
            val payload = hashMapOf("entriesData" to data, "updatedAt" to Timestamp.now())
            db.collection("users").document(user.uid).set(payload)
        }
    }

    private fun pullCloudToLocal() {
        val user = auth.currentUser ?: return
        db.collection("users").document(user.uid).get().addOnSuccessListener { snap ->
            val data = snap.getString("entriesData") ?: return@addOnSuccessListener
            val jsData = data.replace("\\", "\\\\").replace("\"", "\\\"")
            val script = "localStorage.setItem('entriesData', \"$jsData\");"
            webView.evaluateJavascript(script) { _ -> webView.reload() }
        }
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}
