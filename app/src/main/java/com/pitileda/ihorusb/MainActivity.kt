package com.pitileda.ihorusb

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.*
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var usb: UsbManager
    private var fd: ParcelFileDescriptor? = null
    private var inS: FileInputStream? = null
    private var outS: OutputStream? = null
    @Volatile private var ioThread: Thread? = null
    private val writeLock = Any()

    private lateinit var status: TextView
    private lateinit var input: EditText
    private lateinit var sendBtn: Button
    private lateinit var txLog: TextView
    private lateinit var rxLog: TextView

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        status = TextView(this).apply { "Waiting for accessory...".also { text = it } }
        input = EditText(this).apply {
            hint = "Type to send"
            setSingleLine(false)
            imeOptions = EditorInfo.IME_FLAG_NO_ENTER_ACTION
            minLines = 3
        }
        sendBtn = Button(this).apply { text = "Send" }
        txLog = TextView(this).apply { text = "" }
        rxLog = TextView(this).apply { text = "" }

        fun makeLogBox(title: String, logView: TextView): LinearLayout {
            val titleView = TextView(this).apply { text = title }

            val scroll = ScrollView(this).apply {
                isVerticalScrollBarEnabled = true
                isScrollbarFadingEnabled = false      // keep the scrollbar visible
                scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
                isFillViewport = true                 // ScrollView fills its box
                addView(
                    logView,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                )
            }

            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleView,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                )
                addView(scroll,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        0,
                        1f
                    )
                )
            }
        }

        val txBox = makeLogBox("Transmitted", txLog)
        val rxBox = makeLogBox("Received", rxLog)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(status,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            addView(input,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            addView(sendBtn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            // Each box: height 0 with weight 1 -> both share remaining height
            addView(txBox,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0, 1f
                )
            )
            addView(rxBox,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0, 1f
                )
            )
        }
        setContentView(layout)

        fun sendRaw(text: String) {
            val os = outS ?: run { appendAndScroll(txLog, "[not connected]\n"); return }
            thread {
                try {
                    val data = text.toByteArray(Charsets.UTF_8)
                    synchronized(writeLock) {
                        os.write(data)
                        os.flush()
                    }
                    runOnUiThread { appendAndScroll(txLog, data.toDisplay() + "\n") }
                } catch (e: Exception) {
                    runOnUiThread { appendAndScroll(txLog, "[TX ERR] ${e.message}\n") }
                }
            }
        }

        sendBtn.setOnClickListener {
            val msg = input.text.toString()
            if (msg.isNotEmpty()) {
                sendRaw(msg)
                input.text = null
            }
        }

        usb = getSystemService(UsbManager::class.java)
        handleIntent(intent)
        usb.accessoryList?.firstOrNull()?.let { openIfNeeded(it, ::appendAndScroll) }
    }

    private fun appendAndScroll(tv: TextView, s: String) {
        tv.append(s)
        // parent of tv is ScrollView (by construction in makeLogBox)
        val sc = tv.parent as? ScrollView
        sc?.post {
            // ensure we scroll after layout has measured the new height
            sc.smoothScrollTo(0, tv.bottom)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); handleIntent(intent)
    }

    private fun handleIntent(i: Intent) {
        val text = i.action
        if (text == UsbManager.ACTION_USB_ACCESSORY_ATTACHED) i.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY)
            ?.let { openIfNeeded(it, ::appendAndScroll) }
        else if (text == UsbManager.ACTION_USB_ACCESSORY_DETACHED) closeIo()
    }

    @Synchronized private fun openIfNeeded(a: UsbAccessory,
                                           uiAppender: ((TextView, String) -> Unit)? = null) {
        if (fd != null) return
        val opened = usb.openAccessory(a) ?: return
        fd = opened
        inS = FileInputStream(opened.fileDescriptor)
        outS = FileOutputStream(opened.fileDescriptor)
        status.text = "Accessory opened: ${a.model}"

        ioThread = thread(name = "aoa-rx", start = true) {
            val buf = ByteArray(512)
            try {
                while (!Thread.interrupted()) {
                    val n = inS!!.read(buf)
                    if (n <= 0) break
                    val chunk = buf.copyOf(n)
                    runOnUiThread {
                        uiAppender?.invoke(rxLog, chunk.toDisplay() + "\n")
                    }
                    try {
                        val data = ("ECHO: " + String(chunk, Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
                        synchronized(writeLock) {
                            outS?.write(data)
                            outS?.flush()
                        }
                        runOnUiThread { uiAppender?.invoke(txLog, "[echoed ${data.size} bytes]\n") }
                    } catch (e: Exception) {
                        runOnUiThread { uiAppender?.invoke(txLog, "[echo error] ${e.message}\n") }
                    }
                }
            } catch (_: Exception) {
            } finally { closeIo() }
        }
    }

    @Synchronized private fun closeIo() {
        try { ioThread?.interrupt() } catch (_: Exception) {}
        ioThread = null
        try { inS?.close() } catch (_: Exception) {}
        try { outS?.close() } catch (_: Exception) {}
        try { fd?.close() } catch (_: Exception) {}
        inS = null; outS = null; fd = null
        runOnUiThread { status.text = "Accessory closed" }
    }

    override fun onDestroy() { closeIo(); super.onDestroy() }

    // helper for logs (prints ASCII, escapes others)
    private fun ByteArray.toDisplay(): String {
        val sb = StringBuilder()
        for (b in this) {
            val c = (b.toInt() and 0xFF).toChar()
            when (c) {
                '\n' -> sb.append("\\n\n")     // keep a real newline for readability
                '\r' -> sb.append("\\r")
                in ' '..'~' -> sb.append(c)
                else -> sb.append(String.format("\\x%02X", b))
            }
        }
        return sb.toString()
    }
}