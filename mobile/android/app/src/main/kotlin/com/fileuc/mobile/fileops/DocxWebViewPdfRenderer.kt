package com.fileuc.mobile.fileops

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Offline, hardened Android WebView renderer that converts self-contained styled HTML
 * (produced by Rust `docx_to_html_file`) into a crisp, multi-page **vector** A4 PDF.
 *
 * Security & memory guarantees:
 * - JavaScript, DOM storage, file access, content access, and network loads are ALL disabled.
 * - `shouldInterceptRequest` blocks any request outside `about:blank` / `data:`.
 * - Runs on `Dispatchers.Main` with a hard 25s timeout and always calls `webView.destroy()`.
 * - Uses public `android.graphics.pdf.PdfDocument` (no hidden PrintDocumentAdapter APIs).
 */
internal object DocxWebViewPdfRenderer {
    // A4 dimensions in PostScript points (72 DPI)
    private const val A4_WIDTH_PT = 595
    private const val A4_HEIGHT_PT = 842

    // Logical layout width at ~96 DPI matching `docx_html.rs` CSS (`max-width: 794px`)
    private const val LAYOUT_WIDTH_PX = 794
    private const val SCALE_PX_TO_PT = A4_WIDTH_PT.toFloat() / LAYOUT_WIDTH_PX.toFloat()
    private val PAGE_HEIGHT_PX = (A4_HEIGHT_PT.toFloat() / SCALE_PX_TO_PT).roundToInt()

    suspend fun renderHtmlFileToPdf(
        context: Context,
        htmlFile: File,
        outputPdf: File
    ): Boolean {
        val html = runCatching { htmlFile.readText(Charsets.UTF_8) }.getOrNull() ?: return false
        if (html.isBlank()) return false

        return withTimeoutOrNull(25_000L) {
            withContext(Dispatchers.Main) {
                renderOnMainThread(context.applicationContext, html, outputPdf)
            }
        } ?: false
    }

    private suspend fun renderOnMainThread(
        appContext: Context,
        html: String,
        outputPdf: File
    ): Boolean {
        var webView: WebView? = null
        return try {
            runCatching { WebView.enableSlowWholeDocumentDraw() }
            val ready = CompletableDeferred<Boolean>()
            val wv = WebView(appContext)
            webView = wv

            wv.setBackgroundColor(Color.WHITE)
            wv.isVerticalScrollBarEnabled = false
            wv.isHorizontalScrollBarEnabled = false
            wv.settings.apply {
                javaScriptEnabled = false
                domStorageEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = true
                blockNetworkImage = true
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
                loadsImagesAutomatically = true // data: URIs still render with blockNetworkImage=true
                useWideViewPort = false
                loadWithOverviewMode = false
            }

            wv.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val scheme = request?.url?.scheme?.lowercase().orEmpty()
                    if (scheme == "data" || scheme == "about") return null
                    return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    ready.complete(true)
                }

                override fun onReceivedError(
                    view: WebView?,
                    errorCode: Int,
                    description: String?,
                    failingUrl: String?
                ) {
                    if (!ready.isCompleted) ready.complete(false)
                }
            }

            wv.layout(0, 0, LAYOUT_WIDTH_PX, PAGE_HEIGHT_PX)
            wv.loadDataWithBaseURL("about:blank", html, "text/html", "UTF-8", null)
            val loaded = ready.await()
            if (!loaded) return false

            // Give WebView layout/font engine a brief frame to settle content height
            delay(160L)
            wv.measure(
                View.MeasureSpec.makeMeasureSpec(LAYOUT_WIDTH_PX, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val measuredHeight = wv.measuredHeight.coerceAtLeast(wv.contentHeight.coerceAtLeast(PAGE_HEIGHT_PX))
            wv.layout(0, 0, LAYOUT_WIDTH_PX, measuredHeight)
            delay(60L)

            val doc = PdfDocument()
            try {
                val totalHeight = measuredHeight.coerceAtLeast(PAGE_HEIGHT_PX)
                val pageCount = ceil(totalHeight.toDouble() / PAGE_HEIGHT_PX.toDouble())
                    .toInt()
                    .coerceIn(1, 200)

                for (pageIdx in 0 until pageCount) {
                    val pageInfo = PdfDocument.PageInfo.Builder(
                        A4_WIDTH_PT,
                        A4_HEIGHT_PT,
                        pageIdx + 1
                    ).create()
                    val page = doc.startPage(pageInfo)
                    val canvas: Canvas = page.canvas
                    canvas.drawColor(Color.WHITE)
                    canvas.save()
                    canvas.scale(SCALE_PX_TO_PT, SCALE_PX_TO_PT)
                    canvas.translate(0f, -(pageIdx * PAGE_HEIGHT_PX).toFloat())
                    wv.draw(canvas)
                    canvas.restore()
                    doc.finishPage(page)
                }

                outputPdf.parentFile?.mkdirs()
                FileOutputStream(outputPdf).use { fos ->
                    doc.writeTo(fos)
                }
                outputPdf.exists() && outputPdf.length() > 0L
            } finally {
                doc.close()
            }
        } catch (_: Throwable) {
            false
        } finally {
            webView?.let { wv ->
                runCatching { wv.stopLoading() }
                runCatching { wv.destroy() }
            }
        }
    }
}
