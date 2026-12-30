package ao.studio.cam

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import com.google.zxing.integration.android.IntentIntegrator
import okhttp3.*
import org.json.JSONObject
import org.webrtc.*
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class MainActivity : Activity() {
    private class Peer(val pc: PeerConnection, val perfil: String) { var bytes = 0L; var t = 0L; var kbps = 0L; var perda = 0.0; var rtt = 0.0 }

    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("cam", MODE_PRIVATE) }
    private val egl by lazy { EglBase.create() }
    private lateinit var factory: PeerConnectionFactory
    private var capturer: CameraVideoCapturer? = null
    private var track: VideoTrack? = null
    private var ws: WebSocket? = null
    private val peers = HashMap<String, Peer>()
    private var qual = 720
    private var noAr = false
    private var visivel = false
    private var escuro = false
    private lateinit var status: TextView
    private lateinit var borda: View

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        qual = prefs.getInt("qual", 720)
        montarEcra()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) iniciar()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    private lateinit var video: SurfaceViewRenderer
    private fun montarEcra() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(23, 32, 43)) }
        video = SurfaceViewRenderer(this)
        root.addView(video)
        borda = View(this)
        root.addView(borda)
        status = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f; setShadowLayer(4f, 0f, 0f, Color.BLACK); setPadding(32, 24, 32, 24) }
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 24, 0) }
        fun botao(t: String, f: () -> Unit) = col.addView(Button(this).apply { text = t; setOnClickListener { f() } })
        botao("Ler QR") { IntentIntegrator(this).setBeepEnabled(false).setOrientationLocked(false).initiateScan() }
        botao("Colar link") { perguntar("Link da câmara", "") { usarLink(it) } }
        botao("Nome") { perguntar("Nome da câmara", nome()) { mudarNome(it) } }
        botao("Escurecer") { escuro = !escuro; window.attributes = window.attributes.apply { screenBrightness = if (escuro) 0.01f else -1f } }
        root.addView(col, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.END))
        setContentView(root)
    }

    private fun iniciar() {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions())
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        video.init(egl.eglBaseContext, null)
        val cams = Camera2Enumerator(this)
        val traseira = cams.deviceNames.firstOrNull { cams.isBackFacing(it) } ?: return dizer("Este telemóvel não tem câmara traseira.")
        val source = factory.createVideoSource(false)
        capturer = cams.createCapturer(traseira, null).also {
            it.initialize(SurfaceTextureHelper.create("captura", egl.eglBaseContext), applicationContext, source.capturerObserver)
        }
        track = factory.createVideoTrack("v", source).also { it.addSink(video) }
        if (visivel) filmar()
        val link = prefs.getString("link", null)
        if (link == null) dizer("Toque em Ler QR e aponte ao QR de câmara do Studio.") else ligar(link)
        ui.post(ciclo)
    }

    private fun tamanho() = when (qual) { 1080 -> 1920 to 1080; 480 -> 854 to 480; else -> 1280 to 720 }
    private fun filmar() { val (w, h) = tamanho(); capturer?.startCapture(w, h, 30) }
    private fun dizer(t: String) { status.text = t }
    private fun nome() = prefs.getString("nome", "Câmara")!!
    private fun uid() = prefs.getString("uid", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("uid", it).apply() }
    private fun perguntar(titulo: String, valor: String, ok: (String) -> Unit) {
        val campo = EditText(this).apply { setText(valor); isSingleLine = true }
        AlertDialog.Builder(this).setTitle(titulo).setView(campo).setNegativeButton("Cancelar", null)
            .setPositiveButton("OK") { _, _ -> campo.text.toString().trim().let { if (it.isNotEmpty()) ok(it) } }.show()
    }

    private fun usarLink(link: String) {
        val u = Uri.parse(link)
        if (u.scheme != "https" || u.path != "/camera" || u.getQueryParameter("k") == null || u.getQueryParameter("fp") == null)
            return dizer("Esse não é o QR de câmara. Use o Studio 1.11 ou mais recente.")
        prefs.edit().putString("link", link).apply()
        if (track != null) ligar(link)
    }

    /* só aceita o certificado cuja impressão digital veio no QR */
    private fun cliente(fp: String): OkHttpClient {
        val confiar = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<out X509Certificate>, a: String) = throw CertificateException()
            override fun checkServerTrusted(c: Array<out X509Certificate>, a: String) {
                val h = MessageDigest.getInstance("SHA-256").digest(c[0].encoded).joinToString("") { "%02x".format(it) }
                if (!h.equals(fp, true)) throw CertificateException("certificado diferente do QR")
            }
            override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(confiar), null) }
        return OkHttpClient.Builder().sslSocketFactory(ssl.socketFactory, confiar).hostnameVerifier { _, _ -> true }
            .pingInterval(5, TimeUnit.SECONDS).build()
    }

    private fun ligar(link: String) {
        ui.removeCallbacks(religar)
        ws?.cancel()
        val u = Uri.parse(link)
        val url = "https://${u.encodedAuthority}/ws?role=camera&k=${Uri.encode(u.getQueryParameter("k"))}"
        dizer("A ligar ao Studio…")
        ws = cliente(u.getQueryParameter("fp")!!).newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            fun meu(s: WebSocket, f: () -> Unit) { ui.post { if (s === ws) f() } }
            override fun onOpen(webSocket: WebSocket, response: Response) = meu(webSocket) { ola(); atualizar() }
            override fun onMessage(webSocket: WebSocket, text: String) = meu(webSocket) { receber(JSONObject(text)) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = meu(webSocket) {
                webSocket.close(1000, null)
                if (code == 4001) { fecharTodos(); ws = null; dizer("Código anulado. Leia o QR de novo.") } else perdeu()
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = meu(webSocket) { perdeu() }
        })
    }
    private val religar = Runnable { prefs.getString("link", null)?.let { ligar(it) } }
    private fun perdeu() { ws = null; dizer("Sem ligação ao computador. A tentar de novo…"); ui.removeCallbacks(religar); ui.postDelayed(religar, 1500) }

    private fun enviar(o: JSONObject) { ws?.send(o.toString()) }
    private fun sinal(para: String, dados: JSONObject) = enviar(JSONObject().put("t", "sig").put("para", para).put("dados", dados))
    private fun ola() = enviar(JSONObject().put("t", "hello").put("nome", nome()).put("uid", uid()).put("info", "Studio Cam Android"))
    private fun mudarNome(n: String) { prefs.edit().putString("nome", n.take(30)).apply(); ola(); atualizar() }

    private fun receber(m: JSONObject) {
        when (m.optString("t")) {
            "nome" -> { prefs.edit().putString("nome", m.getString("nome")).apply(); atualizar() }
            "ver" -> oferecer(m.getString("de"), m.optString("perfil", "saida"), m.optString("sid"))
            "sig" -> {
                val d = m.optJSONObject("dados") ?: return
                val p = peers[m.optString("de") + ":" + d.optString("sid")] ?: return
                d.optJSONObject("sdp")?.let { p.pc.setRemoteDescription(Sdp(), SessionDescription(SessionDescription.Type.ANSWER, it.getString("sdp"))) }
                d.optJSONObject("cand")?.let { p.pc.addIceCandidate(IceCandidate(it.optString("sdpMid"), it.optInt("sdpMLineIndex"), it.getString("candidate"))) }
            }
            "cmd" -> when (m.optString("acao")) {
                "tally" -> { noAr = m.optString("valor") == "ar"; atualizar() }
                "nome" -> mudarNome(m.optString("valor"))
                "qualidade" -> {
                    qual = m.optInt("valor", 720); prefs.edit().putInt("qual", qual).apply()
                    val (w, h) = tamanho(); capturer?.changeCaptureFormat(w, h, 30)
                    peers.values.forEach { aplicarPerfil(it) }; atualizar()
                }
            }
        }
    }

    private fun oferecer(viewer: String, perfil: String, sid: String) {
        val chave = "$viewer:$sid"
        fechar(chave)
        val cfg = PeerConnection.RTCConfiguration(emptyList()).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
        val pc = factory.createPeerConnection(cfg, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) { ui.post {
                sinal(viewer, JSONObject().put("sid", sid).put("cand", JSONObject().put("candidate", c.sdp).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex)))
            } }
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
                if (s == PeerConnection.PeerConnectionState.FAILED) ui.post { fechar(chave) }
            }
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
            override fun onAddStream(s: MediaStream?) {}
            override fun onRemoveStream(s: MediaStream?) {}
            override fun onDataChannel(d: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
        }) ?: return
        val p = Peer(pc, perfil)
        peers[chave] = p
        pc.addTrack(track, listOf("s"))
        pc.createOffer(object : Sdp() {
            override fun onCreateSuccess(d: SessionDescription) { ui.post {
                if (peers[chave] !== p) return@post
                pc.setLocalDescription(Sdp(), d)
                sinal(viewer, JSONObject().put("sid", sid).put("sdp", JSONObject().put("type", "offer").put("sdp", d.description)))
                aplicarPerfil(p)
            } }
        }, MediaConstraints())
    }
    private fun aplicarPerfil(p: Peer) {
        val s = p.pc.senders.firstOrNull { it.track()?.kind() == "video" } ?: return
        val params = s.parameters
        val mini = p.perfil == "mini"
        params.encodings.forEach {
            it.maxBitrateBps = if (mini) 380_000 else when (qual) { 1080 -> 6_000_000; 480 -> 1_200_000; else -> 3_500_000 }
            it.scaleResolutionDownBy = if (mini) 3.0 else 1.0
            it.maxFramerate = if (mini) 12 else 30
        }
        s.parameters = params
    }
    private fun fechar(k: String) { peers.remove(k)?.pc?.dispose() }
    private fun fecharTodos() = peers.keys.toList().forEach { fechar(it) }

    private val ciclo = object : Runnable { override fun run() { medir(); atualizar(); ui.postDelayed(this, 2000) } }
    private fun medir() = peers.values.forEach { p ->
        p.pc.getStats { r -> ui.post {
            r.statsMap.values.filter { it.members["kind"] == "video" }.forEach { s ->
                if (s.type == "outbound-rtp") {
                    val bytes = (s.members["bytesSent"] as? Number)?.toLong() ?: 0L
                    val agora = System.currentTimeMillis()
                    if (p.t > 0 && agora > p.t) p.kbps = (bytes - p.bytes) * 8 / (agora - p.t)
                    p.bytes = bytes; p.t = agora
                }
                if (s.type == "remote-inbound-rtp") {
                    p.perda = ((s.members["fractionLost"] as? Number)?.toDouble() ?: 0.0) * 100
                    p.rtt = ((s.members["roundTripTime"] as? Number)?.toDouble() ?: 0.0) * 1000
                }
            }
        } }
    }
    private fun atualizar() {
        borda.background = GradientDrawable().apply { setStroke(if (noAr) 18 else 0, Color.rgb(217, 45, 58)) }
        val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
        val bat = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (ws == null) return
        val (w, h) = tamanho()
        val p = peers.values.filter { it.perfil == "saida" }.maxByOrNull { it.kbps }
        dizer((if (noAr) "NO AR  " else "") + "${nome()}  ·  ${h}p  ·  bateria $bat%")
        enviar(JSONObject().put("t", "estado").put("est", JSONObject()
            .put("bat", bat).put("carregando", bm.isCharging).put("w", w).put("h", h).put("orient", "paisagem")
            .put("qual", qual).put("fps", 30).put("kbps", p?.kbps ?: 0).put("perda", p?.perda ?: 0.0).put("rtt", p?.rtt ?: 0.0)
            .put("limite", "").put("noAr", noAr).put("visivel", visivel).put("conexoes", peers.size)
            .put("lanterna", false).put("audio", false).put("frontal", false).put("facing", "environment")))
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) {
        if (r.firstOrNull() == PackageManager.PERMISSION_GRANTED) iniciar() else dizer("Sem permissão para a câmara. Ative nas definições do telemóvel.")
    }
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(c: Int, r: Int, d: Intent?) {
        IntentIntegrator.parseActivityResult(c, r, d)?.contents?.let { usarLink(it) }
    }
    override fun onStart() { super.onStart(); visivel = true; filmar() }
    override fun onStop() { visivel = false; capturer?.stopCapture(); atualizar(); super.onStop() }
    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null); ws?.cancel(); ws = null; fecharTodos()
        capturer?.dispose(); video.release()
        super.onDestroy()
    }
}

open class Sdp : SdpObserver {
    override fun onCreateSuccess(d: SessionDescription) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(e: String?) {}
    override fun onSetFailure(e: String?) {}
}
