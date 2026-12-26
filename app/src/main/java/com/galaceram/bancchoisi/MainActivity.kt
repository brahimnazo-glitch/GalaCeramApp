package com.galaceram.bancchoisi

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.util.Base64
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
        }

        webView.addJavascriptInterface(AndroidBridge(this), "AndroidBridge")

        webView.webChromeClient = WebChromeClient()

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // Override window.print() so it triggers Android's native PrintManager
                view?.evaluateJavascript(
                    """
                    (function() {
                        window.print = function() {
                            if (window.AndroidBridge && window.AndroidBridge.printPage) {
                                window.AndroidBridge.printPage();
                            }
                        };
                    })();
                    """.trimIndent(),
                    null
                )
            }
        }

        webView.setDownloadListener(DownloadListener { url, _, contentDisposition, mimeType, _ ->
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType ?: "application/pdf")
                .ifBlank { "banc_choisi_${System.currentTimeMillis()}.pdf" }

            if (url.startsWith("blob:")) {
                val safeUrl = url.replace("'", "\\'")
                val safeName = fileName.replace("'", "\\'")
                val js = """
                    (function() {
                        fetch('$safeUrl')
                            .then(res => res.blob())
                            .then(blob => {
                                var reader = new FileReader();
                                reader.onloadend = function() {
                                    if (window.AndroidBridge && window.AndroidBridge.saveBase64File) {
                                        window.AndroidBridge.saveBase64File(reader.result, '$safeName');
                                    }
                                };
                                reader.readAsDataURL(blob);
                            })
                            .catch(err => console.error('Blob download error:', err));
                    })();
                """.trimIndent()
                webView.evaluateJavascript(js, null)
            } else if (url.startsWith("data:")) {
                AndroidBridge(this).saveBase64File(url, fileName)
            } else {
                Toast.makeText(this, "جاري فتح الرابط...", Toast.LENGTH_SHORT).show()
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    finish()
                }
            }
        })

        webView.loadUrl("file:///android_asset/index.html")
    }

    inner class AndroidBridge(private val context: Context) {

        @JavascriptInterface
        fun printPage() {
            runOnUiThread {
                val printManager = context.getSystemService(Context.PRINT_SERVICE) as PrintManager
                val adapter = webView.createPrintDocumentAdapter("GALA_CERAM_Banc_Choisi")
                printManager.print(
                    "GALA_CERAM_Banc_Choisi",
                    adapter,
                    PrintAttributes.Builder().build()
                )
            }
        }

        @JavascriptInterface
        fun saveBase64File(dataUrl: String, fileName: String) {
            try {
                val base64Part = dataUrl.substringAfter("base64,", "")
                if (base64Part.isEmpty()) return
                val bytes = Base64.decode(base64Part, Base64.DEFAULT)

                val finalName = if (fileName.endsWith(".pdf", ignoreCase = true)) {
                    fileName
                } else {
                    "$fileName.pdf"
                }

                // 1. Save to Downloads folder
                val savedUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, finalName)
                        put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val resolver = context.contentResolver
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        resolver.openOutputStream(uri)?.use { it.write(bytes) }
                        values.clear()
                        values.put(MediaStore.Downloads.IS_PENDING, 0)
                        resolver.update(uri, values, null, null)
                    }
                    uri
                } else {
                    @Suppress("DEPRECATION")
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    if (!dir.exists()) dir.mkdirs()
                    val file = File(dir, finalName)
                    FileOutputStream(file).use { it.write(bytes) }
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }

                // 2. Also cache a copy for instant open/share
                val cacheFile = File(context.cacheDir, finalName)
                FileOutputStream(cacheFile).use { it.write(bytes) }
                val shareUri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    cacheFile
                )

                runOnUiThread {
                    Toast.makeText(
                        context,
                        "تم حفظ الملف في التنزيلات: $finalName",
                        Toast.LENGTH_LONG
                    ).show()

                    val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(savedUri ?: shareUri, "application/pdf")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(viewIntent, "فتح أو مشاركة ملف PDF")
                    try {
                        context.startActivity(chooser)
                    } catch (_: Exception) {
                        // Ignore if no PDF viewer installed
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(
                        context,
                        "تعذر حفظ الملف: ${e.localizedMessage}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }
}
