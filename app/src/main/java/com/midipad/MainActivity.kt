package com.midipad
import android.app.Activity
import android.media.midi.*
import android.os.*
import android.view.WindowManager
import android.webkit.*

class MainActivity : Activity() {
  private var port: MidiInputPort? = null
  private var dev: MidiDevice? = null
  private lateinit var mm: MidiManager
  private val h = Handler(Looper.getMainLooper())

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    mm = getSystemService(MIDI_SERVICE) as MidiManager
    val wv = WebView(this)
    wv.settings.javaScriptEnabled = true
    wv.settings.domStorageEnabled = true
    wv.webChromeClient = WebChromeClient()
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

  inner class Js {
    @JavascriptInterface fun cc(ch: Int, cc: Int, v: Int) {
      port?.send(byteArrayOf((0xB0 or (ch and 15)).toByte(), cc.toByte(), v.toByte()), 0, 3)
    }
    @JavascriptInterface fun ok(): Boolean { if (port == null) h.post { connect() }; return port != null }
  }
}
