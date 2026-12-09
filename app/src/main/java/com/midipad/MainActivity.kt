package com.midipad
import android.app.Activity
import android.media.midi.*
import android.os.*
import android.content.Intent
import android.net.Uri
import android.view.WindowManager
import android.webkit.*

class MainActivity : Activity() {
  private var port: MidiInputPort? = null
  private var dev: MidiDevice? = null
  private lateinit var mm: MidiManager
  private val h = Handler(Looper.getMainLooper())
  private var cb: ValueCallback<Array<Uri>>? = null

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    mm = getSystemService(MIDI_SERVICE) as MidiManager
    val wv = WebView(this)
    wv.settings.javaScriptEnabled = true
    wv.settings.domStorageEnabled = true
    wv.webChromeClient = object : WebChromeClient() {
      override fun onShowFileChooser(v: WebView?, c: ValueCallback<Array<Uri>>?, p: WebChromeClient.FileChooserParams?): Boolean {
        cb?.onReceiveValue(null); cb = c
        val i = Intent(Intent.ACTION_GET_CONTENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "image/*" }
        startActivityForResult(Intent.createChooser(i, "Image"), 1); return true
      }
    }
    wv.addJavascriptInterface(Js(), "Android")
    setContentView(wv)
    wv.loadUrl("file:///android_asset/index.html")
    mm.registerDeviceCallback(object : MidiManager.DeviceCallback() {
      override fun onDeviceAdded(d: MidiDeviceInfo) { connect() }
      override fun onDeviceRemoved(d: MidiDeviceInfo) { port = null; dev = null; connect() }
    }, h)
    connect()
  }

  private fun connect() {
    if (port != null) return
    val list = mm.devices.filter { it.inputPortCount > 0 }
    val info = list.firstOrNull { (it.properties.getString(MidiDeviceInfo.PROPERTY_NAME) ?: "").contains("eripheral", true) } ?: list.firstOrNull() ?: return
    mm.openDevice(info, { d -> if (d != null) { dev = d; port = d.openInputPort(0) } }, h)
  }

  override fun onActivityResult(r: Int, c: Int, d: Intent?) {
    val u = d?.data
    cb?.onReceiveValue(if (c == RESULT_OK && u != null) arrayOf(u) else null); cb = null
  }

  inner class Js {
    @JavascriptInterface fun raw(a: Int, b: Int, c: Int) { port?.send(byteArrayOf(a.toByte(), b.toByte(), c.toByte()), 0, 3) }
    @JavascriptInterface fun cc(ch: Int, cc: Int, v: Int) {
      port?.send(byteArrayOf((0xB0 or (ch and 15)).toByte(), cc.toByte(), v.toByte()), 0, 3)
    }
    @JavascriptInterface fun ok(): Boolean { if (port == null) h.post { connect() }; return port != null }
  }
}
