package com.midipad
import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Intent
import android.content.pm.PackageManager
import android.media.midi.*
import android.net.Uri
import android.os.*
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.*
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

@SuppressLint("MissingPermission")
class MainActivity : Activity() {
  // ---------- USB MIDI ----------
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
  private var imm = true

  // ---------- Bluetooth MIDI (BLE, rôle périphérique) ----------
  private val MIDI_SVC = UUID.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700")
  private val MIDI_CHR = UUID.fromString("7772E5DB-3868-4112-A1A9-F2669D106BF3")
  private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
  private var gatt: BluetoothGattServer? = null
  private var chr: BluetoothGattCharacteristic? = null
  private var bleDev: BluetoothDevice? = null
  private var notif = false
  private var advOn = false
  private var wantBle = false
  private var bleMtu = 23
  private var origName: String? = null
  private var busy = false
  private val q = ConcurrentLinkedQueue<ByteArray>()

  private fun js(code: String) { web.post { web.evaluateJavascript(code, null) } }

  private fun out(b: ByteArray) {
    port?.send(b, 0, b.size)
    if (bleDev != null && notif) bleEncode(b).forEach { bleOut(it) }
  }
  private fun tx(b: IntArray) = out(ByteArray(b.size) { b[it].toByte() })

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
        if (st >= 0xF8) { if (st <= 0xFC && st != 0xF9) js("onClk($st,${(if (timestamp != 0L) timestamp else System.nanoTime()) / 1000})"); i++; continue }
        if (inSx) {
          if (st == 0xF7) { sx.write(st); inSx = false; sysex(sx.toByteArray().map { it.toInt() and 0xFF }); sx.reset(); i++; continue }
          if (st < 0x80) { sx.write(st); i++; continue }
          inSx = false; sx.reset()
        }
        if (st == 0xF0) { inSx = true; sx.reset(); sx.write(st); i++; continue }
        if (st == 0xF2 && i + 2 < end) { val sp = (data[i + 1].toInt() and 0x7F) or ((data[i + 2].toInt() and 0x7F) shl 7); js("onSpp($sp)"); i += 3; continue }
        val n = when (st and 0xF0) { 0x80, 0x90, 0xA0, 0xB0, 0xE0 -> 3; 0xC0, 0xD0 -> 2; else -> 1 }
        if (st >= 0x80 && n == 3 && i + 2 < end && (st and 0xF0) != 0xA0 && (st and 0xF0) != 0xE0) {
          val a = data[i + 1].toInt() and 0x7F; val b = data[i + 2].toInt() and 0x7F
          js("onMidi($st,$a,$b)")
        }
        i += n
      }
    }
  }

  // ---------- BLE MIDI : encodage / décodage des paquets ----------
  private fun bleEncode(b: ByteArray): List<ByteArray> {
    val ts = (System.currentTimeMillis() and 0x1FFF).toInt()
    val hd = (0x80 or (ts shr 7)).toByte(); val lo = (0x80 or (ts and 0x7F)).toByte()
    if ((b[0].toInt() and 0xFF) != 0xF0) return listOf(byteArrayOf(hd, lo) + b)
    val max = bleMtu - 3; val body = b.copyOfRange(0, b.size - 1)
    val res = ArrayList<ByteArray>(); var i = 0; var first = true
    while (i < body.size) {
      val room = if (first) max - 2 else max - 1
      val chunk = body.copyOfRange(i, minOf(body.size, i + room))
      res.add(if (first) byteArrayOf(hd, lo) + chunk else byteArrayOf(hd) + chunk)
      i += chunk.size; first = false
    }
    res.add(byteArrayOf(hd, lo, 0xF7.toByte()))
    return res
  }

  private fun bleDecode(d: ByteArray): ByteArray {
    val o = ByteArrayOutputStream(); var i = 1
    while (i < d.size) {
      val b = d[i].toInt() and 0xFF
      if (b >= 0x80) { i++; if (i < d.size && (d[i].toInt() and 0xFF) >= 0x80) { o.write(d[i].toInt()); i++ } }
      else { o.write(b); i++ }
    }
    return o.toByteArray()
  }

  private fun bleOut(p: ByteArray) { q.add(p); pump() }
  @Synchronized private fun pump() {
    if (busy) return
    val p = q.poll() ?: return
    val d = bleDev ?: return
    val c = chr ?: return
    c.value = p
    busy = gatt?.notifyCharacteristicChanged(d, c, false) ?: false
  }

  private val srvCb = object : BluetoothGattServerCallback() {
    override fun onConnectionStateChange(device: BluetoothDevice?, status: Int, newState: Int) {
      if (newState == BluetoothProfile.STATE_CONNECTED) { bleDev = device; advOn = false }
      else { bleDev = null; notif = false; busy = false; q.clear(); if (wantBle) h.post { startAdv() } }
    }
    override fun onMtuChanged(device: BluetoothDevice?, mtu: Int) { bleMtu = mtu }
    override fun onCharacteristicReadRequest(device: BluetoothDevice?, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic?) {
      gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, ByteArray(0))
    }
    override fun onCharacteristicWriteRequest(device: BluetoothDevice?, requestId: Int, characteristic: BluetoothGattCharacteristic?, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
      if (value != null && value.size > 1) { val m = bleDecode(value); rx.onSend(m, 0, m.size, 0) }
      if (responseNeeded) gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
    }
    override fun onDescriptorWriteRequest(device: BluetoothDevice?, requestId: Int, descriptor: BluetoothGattDescriptor?, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
      notif = value != null && value.isNotEmpty() && value[0].toInt() == 1
      if (responseNeeded) gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
    }
    override fun onDescriptorReadRequest(device: BluetoothDevice?, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor?) {
      gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, byteArrayOf(if (notif) 1 else 0, 0))
    }
    override fun onNotificationSent(device: BluetoothDevice?, status: Int) { busy = false; pump() }
  }

  private val advCb = object : AdvertiseCallback() {
    override fun onStartSuccess(s: AdvertiseSettings?) { advOn = true }
    override fun onStartFailure(e: Int) { advOn = false; if (e != ADVERTISE_FAILED_ALREADY_STARTED) js("alert('Bluetooth : annonce impossible (code $e)')") }
  }

  private fun blePerms() = Build.VERSION.SDK_INT < 31 ||
    (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
     checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED)

  private fun startAdv() {
    val ad = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return
    val adv = ad.bluetoothLeAdvertiser ?: return
    val set = AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).setConnectable(true).setTimeout(0).setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH).build()
    val data = AdvertiseData.Builder().setIncludeDeviceName(false).addServiceUuid(ParcelUuid(MIDI_SVC)).build()
    val scan = AdvertiseData.Builder().setIncludeDeviceName(true).build()
    adv.startAdvertising(set, data, scan, advCb)
  }

  private fun startBle() {
    wantBle = true
    if (!blePerms()) { requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE), 3); return }
    val bm = getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
    val ad = bm.adapter
    if (ad == null || !ad.isEnabled) { js("alert('Activez le Bluetooth de la tablette')"); wantBle = false; return }
    if (ad.bluetoothLeAdvertiser == null) { js("alert('Cette tablette ne peut pas se présenter comme appareil MIDI Bluetooth')"); wantBle = false; return }
    if (gatt == null) {
      gatt = bm.openGattServer(this, srvCb)
      val svc = BluetoothGattService(MIDI_SVC, BluetoothGattService.SERVICE_TYPE_PRIMARY)
      val c = BluetoothGattCharacteristic(MIDI_CHR,
        BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
        BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE)
      c.addDescriptor(BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
      svc.addCharacteristic(c); chr = c; gatt!!.addService(svc)
    }
    try { if (origName == null) origName = ad.name; ad.name = "MIDI Pad" } catch (_: Exception) {}
    startAdv()
  }

  private fun stopBle() {
    wantBle = false
    try { (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bluetoothLeAdvertiser?.stopAdvertising(advCb) } catch (_: Exception) {}
    advOn = false
    try { origName?.let { (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter?.name = it } } catch (_: Exception) {}
    origName = null
    try { gatt?.close() } catch (_: Exception) {}
    gatt = null; bleDev = null; notif = false; busy = false; q.clear()
  }

  override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
    if (code == 3 && res.isNotEmpty() && res.all { it == PackageManager.PERMISSION_GRANTED } && wantBle) startBle()
    else if (code == 3) { wantBle = false; js("alert('Autorisation Bluetooth refusée')") }
  }

  // ---------- plein écran ----------
  private fun applyImm() {
    if (Build.VERSION.SDK_INT >= 30) {
      val c = window.insetsController ?: return
      if (imm) { c.hide(WindowInsets.Type.systemBars()); c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE }
      else c.show(WindowInsets.Type.systemBars())
    } else {
      @Suppress("DEPRECATION")
      window.decorView.systemUiVisibility = if (imm) (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN) else 0
    }
  }
  override fun onWindowFocusChanged(f: Boolean) { super.onWindowFocusChanged(f); if (f) applyImm() }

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

  override fun onDestroy() { stopBle(); super.onDestroy() }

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
    @JavascriptInterface fun raw(a: Int, b: Int, c: Int) { out(byteArrayOf(a.toByte(), b.toByte(), c.toByte())) }
    @JavascriptInterface fun cc(ch: Int, cc: Int, v: Int) { out(byteArrayOf((0xB0 or (ch and 15)).toByte(), cc.toByte(), v.toByte())) }
    @JavascriptInterface fun ok(): Boolean { if (port == null) h.post { connect() }; return port != null || bleDev != null }
    @JavascriptInterface fun ble(on: Boolean) { runOnUiThread { if (on) startBle() else stopBle() } }
    @JavascriptInterface fun bt(): Int = if (bleDev != null) (if (notif) 3 else 2) else if (advOn) 1 else 0
    @JavascriptInterface fun fs() { runOnUiThread { imm = !imm; applyImm() } }
  }
}
