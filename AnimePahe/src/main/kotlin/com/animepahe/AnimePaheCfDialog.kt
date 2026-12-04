package com.animepahe

import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import android.app.AlertDialog
import android.webkit.WebViewClient
import androidx.fragment.app.DialogFragment
import kotlinx.coroutines.CompletableDeferred

class AnimePaheCfDialog : DialogFragment() {
    var targetUrl: String = ""
    var deferred: CompletableDeferred<String?>? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): android.app.Dialog {
        val ctx = requireContext()
        val wv = WebView(ctx)
        wv.settings.javaScriptEnabled = true
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                val cookies = CookieManager.getInstance().getCookie(targetUrl)
                if (cookies != null && cookies.contains("cf_clearance")) {
                    deferred?.complete(cookies)
                    dismissAllowingStateLoss()
                }
            }
        }
        wv.loadUrl(targetUrl)
        return android.app.AlertDialog.Builder(ctx).setView(wv).create()
    }

    override fun onDismiss(dialog: android.content.DialogInterface) {
        super.onDismiss(dialog)
        deferred?.complete(null)
    }
}