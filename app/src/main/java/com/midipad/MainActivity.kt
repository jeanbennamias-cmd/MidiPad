package com.midipad
import android.app.Activity
import android.content.Intent
import android.media.midi.*
import android.net.Uri
import android.os.*
import android.view.WindowManager
import android.webkit.*
import java.io.ByteArrayOutputStream

class MainActivity : Activity() {
  private var port: MidiInputPort? = null
  private var dev: MidiDevice? = null
  private var outp: MidiOutputPort? = null
  private lateinit var mm: MidiManager
  private lateinit var web: WebView
  private val h = Handler(Looper.getMainLooper())
  private var cb: ValueCallback<Array<Uri>>? = null
  private var pending = ""
  private val sx = ByteArrayOutputStream()
  private var inSx = false

  private fun js(code: String) { web.post { web.evaluateJavascript(code, null) } }
  private fun tx(b: IntArray) { val a = ByteArray(b.size) { b[it].toByte() }; port?.send(a, 0, a.size) }

  // Émulation de la poignée de main de l'APC40 mkII (Device Inquiry + Introduction)
  private fun sysex(u: List<Int>) {
    if (u.size >= 6 && u[1] == 0x7E && u[3] == 0x06 && u[4] == 0x01) {
      tx(intArrayOf(0xF0, 0x7E, 0x00, 0x06, 0x02, 0x47, 0x29, 0x00, 0x19, 0, 1, 0, 3, 0x7F, 0, 0, 0, 0) + IntArray(16) + intArrayOf(0xF7))
      js("onAPC(0)")
    } else if (u.size >= 8 && u[1] == 0x47 && u[3] == 0x29 && u[4] == 0x60) {
      tx(intArrayOf(0xF0, 0x47, 0x7F, 0x29, 0x61, 0x00, 0x04, 0, 0, 0, 0, 0xF7))
      js("onAPC(1)")
    }
  }

  private val rx = object : MidiReceiver() {
    override fun onSend(data: ByteArray, offset: Int, count: Int, timestamp: Long) {
      var i = offset; val end = offset + count
      while (i < end) {
        val st = data[i].toInt() and 0xFF
        if (st >= 0xF8) { i++; continue }
        if (inSx) {
          if (st == 0xF7) { sx.write(st); inSx = false; sysex(sx.toByteArray().map { it.toInt() and 0xFF }); sx.reset(); i++; continue }
          if (st < 0x80) { sx.write(st); i++; continue }
          inSx = false; sx.reset()
        }
        if (st == 0xF0) { inSx = true; sx.reset(); sx.write(st); i++; continue }
        val n = when (st and 0xF0) { 0x80, 0x90, 0xA0, 0xB0, 0xE0 -> 3; 0xC0, 0xD0 -> 2; else -> 1 }
        if (st >= 0x80 && n == 3 && i + 2 < end && (st and 0xF0) != 0xA0 && (st and 0xF0) != 0xE0) {
          val a = data[i + 1].toInt() and 0x7F; val b = data[i + 2].toInt() and 0x7F
          js("onMidi($st,$a,$b)")
        }
        i += n
      }
    }
  }

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    mm = getSystemService(MIDI_SERVICE) as MidiManager
    val wv = WebView(this); web = wv
    wv.settings.javaScriptEnabled = true
    wv.settings.domStorageEnabled = true
    wv.webChromeClient = object : WebChromeClient() {
      override fun onShowFileChooser(v: WebView?, c: ValueCallback<Array<Uri>>?, p: WebChromeClient.FileChooserParams?): Boolean {
        cb?.onReceiveValue(null); cb = c
        val i = Intent(Intent.ACTION_GET_CONTENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = if (p?.acceptTypes?.any { it.startsWith("image") } == true) "image/*" else "*/*" }
        startActivityForResult(Intent.createChooser(i, "Fichier"), 1); return true
      }
    }
    wv.addJavascriptInterface(Js(), "Android")
    setContentView(wv)
    wv.loadUrl("file:///android_asset/index.html")
    mm.registerDeviceCallback(object : MidiManager.DeviceCallback() {
      override fun onDeviceAdded(d: MidiDeviceInfo) { connect() }
      override fun onDeviceRemoved(d: MidiDeviceInfo) { port = null; dev = null; outp = null; connect() }
    }, h)
    connect()
  }

  private fun connect() {
    if (port != null) return
    val list = mm.devices.filter { it.inputPortCount > 0 }
    val info = list.firstOrNull { (it.properties.getString(MidiDeviceInfo.PROPERTY_NAME) ?: "").contains("eripheral", true) } ?: list.firstOrNull() ?: return
    mm.openDevice(info, { d -> if (d != null) { dev = d; port = d.openInputPort(0); if (info.outputPortCount > 0) { outp = d.openOutputPort(0); outp?.connect(rx) } } }, h)
  }

  override fun onActivityResult(r: Int, c: Int, d: Intent?) {
    val u = d?.data
    if (r == 2) {
      if (c == RESULT_OK && u != null) { contentResolver.openOutputStream(u)?.use { it.write(pending.toByteArray()) }; js("alert('Fichier enregistré')") }
      return
    }
    cb?.onReceiveValue(if (c == RESULT_OK && u != null) arrayOf(u) else null); cb = null
  }

  inner class Js {
    @JavascriptInterface fun saveFile(name: String, text: String) {
      pending = text
      runOnUiThread { startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "application/json"; putExtra(Intent.EXTRA_TITLE, name) }, 2) }
    }
    @JavascriptInterface fun raw(a: Int, b: Int, c: Int) { port?.send(byteArrayOf(a.toByte(), b.toByte(), c.toByte()), 0, 3) }
    @JavascriptInterface fun cc(ch: Int, cc: Int, v: Int) {
      port?.send(byteArrayOf((0xB0 or (ch and 15)).toByte(), cc.toByte(), v.toByte()), 0, 3)
    }
    @JavascriptInterface fun ok(): Boolean { if (port == null) h.post { connect() }; return port != null }
  }
}
