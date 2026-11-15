package com.ansub.tvhome;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageView;

import org.json.JSONObject;

import java.net.HttpURLConnection;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

// One camera, live. It plays the camera's own video over WebRTC, the way Home Assistant's app does:
// the TV's video chip decodes it, at the camera's full frame rate, less than a second behind. The
// WebRTC part runs in the TV's built-in browser (a WebView), which talks to Home Assistant's
// WebSocket API with the same token. If WebRTC doesn't start (an older Home Assistant, no go2rtc),
// the view falls back to Home Assistant's MJPEG stream: still pictures, slower, but works anywhere.
final class CameraView extends FrameLayout {
    interface Listener {
        void playing();  // the picture is moving
        void trouble();  // Home Assistant can't be reached; the view keeps trying
    }

    private static final String TAG = "tvhome";
    // WebRTC that hasn't shown a picture by then counts as not working here.
    private static final long WEBRTC_WAIT_MS = 15000, RETRY_MS = 3000;

    private final HomeAssistant ha;
    private final boolean cover;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ImageView picture;
    private WebView web;
    private boolean pageReady;
    private Runnable afterPage;

    private HomeAssistant.Item cam;
    private Listener listener;
    private int generation;        // which play() the callbacks belong to
    private boolean webrtcPlayed;  // WebRTC has worked in this view: a drop is retried, not given up on
    private boolean useMjpeg;      // WebRTC didn't work: MJPEG from now on
    private boolean playing;

    // MJPEG, while it's the one playing.
    private final AtomicReference<Thread> mjpeg = new AtomicReference<>();
    private final AtomicReference<HttpURLConnection> conn = new AtomicReference<>();

    // cover: fill the view and crop the edges (the corner window); otherwise show the whole picture.
    CameraView(Context c, HomeAssistant ha, boolean cover) {
        super(c);
        this.ha = ha;
        this.cover = cover;
        setBackgroundColor(Color.BLACK);
        picture = new ImageView(c);
        picture.setScaleType(cover ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
        addView(picture, new LayoutParams(-1, -1));
    }

    void play(HomeAssistant.Item cam, Listener listener) {
        stop();
        this.cam = cam;
        this.listener = listener;
        picture.setImageDrawable(null);
        if (useMjpeg || !webrtc()) startMjpeg(++generation);
    }

    // Stops the picture; play() starts it again.
    void stop() {
        generation++;
        playing = false;
        main.removeCallbacksAndMessages(null);
        if (web != null && pageReady) web.evaluateJavascript("stop()", null);
        stopMjpeg();
    }

    // Done with the view for good.
    void release() {
        stop();
        if (web != null) {
            removeView(web);
            web.destroy();
            web = null;
        }
    }

    // ---- WebRTC ----

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private boolean webrtc() {
        final int gen = ++generation;
        if (web == null) {
            try {
                web = new WebView(getContext());
            } catch (Exception e) { // no WebView on this TV
                Log.i(TAG, "Camera: no WebView, using MJPEG: " + e);
                useMjpeg = true;
                return false;
            }
            web.setBackgroundColor(Color.BLACK);
            // The buttons belong to the window around it (Back, left/right, OK), not to the page.
            web.setFocusable(false);
            web.setFocusableInTouchMode(false);
            WebSettings s = web.getSettings();
            s.setJavaScriptEnabled(true);
            s.setMediaPlaybackRequiresUserGesture(false);
            web.addJavascriptInterface(new Bridge(), "tv");
            web.setWebViewClient(new WebViewClient() {
                @Override public void onPageFinished(WebView v, String url) {
                    pageReady = true;
                    if (afterPage != null) { Runnable r = afterPage; afterPage = null; r.run(); }
                }
            });
            web.setWebChromeClient(new android.webkit.WebChromeClient() {
                @Override public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
                    Log.i(TAG, "Camera page: " + m.message());
                    return true;
                }
            });
            addView(web, new LayoutParams(-1, -1));
            // The page is the app's own, given Home Assistant's address as its origin.
            web.loadDataWithBaseURL(ha.server + "/", PAGE, "text/html", "UTF-8", null);
        }
        web.setVisibility(VISIBLE);
        final String js = "start(" + JSONObject.quote(ha.server) + "," + JSONObject.quote(ha.token) + ","
                + JSONObject.quote(cam.entity) + "," + cover + "," + gen + ")";
        if (pageReady) web.evaluateJavascript(js, null);
        else afterPage = () -> { if (gen == generation) web.evaluateJavascript(js, null); };
        main.postDelayed(() -> {
            if (gen == generation && !playing) failed(gen, "no picture after " + WEBRTC_WAIT_MS / 1000 + " s");
        }, WEBRTC_WAIT_MS);
        return true;
    }

    private void failed(int gen, String why) {
        if (gen != generation) return;
        Log.i(TAG, "Camera WebRTC: " + why);
        stop();
        final int next = generation;
        if (webrtcPlayed) {
            // It worked before: the connection dropped. Try WebRTC again.
            if (listener != null) listener.trouble();
            main.postDelayed(() -> { if (next == generation) webrtc(); }, RETRY_MS);
        } else {
            useMjpeg = true;
            if (web != null) web.setVisibility(GONE);
            startMjpeg(++generation);
        }
    }

    // What the page tells the app. Called on a WebView thread, so everything goes to the main one.
    private final class Bridge {
        @JavascriptInterface public void playing(final int gen) {
            main.post(() -> {
                if (gen != generation || playing) return;
                playing = true;
                webrtcPlayed = true;
                if (listener != null) listener.playing();
            });
        }

        @JavascriptInterface public void failed(final int gen, final String why) {
            main.post(() -> CameraView.this.failed(gen, why));
        }
    }

    // Home Assistant's WebRTC over its WebSocket API: ask for the ICE servers, send an offer for
    // video only (sound would take the TV's audio from whatever is playing), get the answer and trade ICE candidates. Home Assistant's
    // built-in go2rtc bridges it to the camera's own stream.
    private static final String PAGE = "<!doctype html><html><head><meta name=viewport content='width=device-width'>"
        + "<style>html,body{margin:0;height:100%;background:#000;overflow:hidden}"
        + "video{width:100%;height:100%;object-fit:contain;background:#000}</style></head><body>"
        + "<video id=v autoplay muted playsinline></video><script>\n"
        + "let ws=null,pc=null,gen=0;\n"
        + "const v=document.getElementById('v');\n"
        + "function stop(){gen=0;if(ws){ws.onclose=null;try{ws.close()}catch(e){}}if(pc){try{pc.close()}catch(e){}}ws=pc=null;v.srcObject=null}\n"
        + "function start(server,token,entity,cover,g){\n"
        + " stop();gen=g;v.style.objectFit=cover?'cover':'contain';\n"
        + " let id=0,cfgId=0,offerId=0,session=null,mine=[],theirs=[],told=false;\n"
        + " const fail=why=>{if(gen===g&&!told){told=true;tv.failed(g,String(why))}};\n"
        + " const send=m=>{m.id=++id;ws.send(JSON.stringify(m));return m.id};\n"
        + " const sendCandidate=c=>send({type:'camera/webrtc/candidate',entity_id:entity,session_id:session,candidate:c});\n"
        + " v.onplaying=()=>{if(gen===g)tv.playing(g)};\n"
        + " ws=new WebSocket(server.replace(/^http/,'ws')+'/api/websocket');\n"
        + " ws.onclose=()=>fail('WebSocket closed');\n"
        + " ws.onmessage=async e=>{\n"
        + "  if(gen!==g)return;\n"
        + "  const m=JSON.parse(e.data);\n"
        + "  try{\n"
        + "   if(m.type==='auth_required')ws.send(JSON.stringify({type:'auth',access_token:token}));\n"
        + "   else if(m.type==='auth_invalid')fail('token refused');\n"
        + "   else if(m.type==='auth_ok')cfgId=send({type:'camera/webrtc/get_client_config',entity_id:entity});\n"
        + "   else if(m.id===cfgId&&m.type==='result'){\n"
        + "    if(!m.success)return fail('no WebRTC: '+(m.error&&m.error.message));\n"
        + "    pc=new RTCPeerConnection(m.result.configuration||{});\n"
        + "    pc.addTransceiver('video',{direction:'recvonly'});\n"
        + "    pc.ontrack=ev=>{if(!v.srcObject)v.srcObject=ev.streams[0]||new MediaStream([ev.track]);else if(!ev.streams[0])v.srcObject.addTrack(ev.track)};\n"
        + "    pc.onicecandidate=ev=>{if(!ev.candidate)return;const c={candidate:ev.candidate.candidate,sdpMid:ev.candidate.sdpMid,sdpMLineIndex:ev.candidate.sdpMLineIndex};if(session)sendCandidate(c);else mine.push(c)};\n"
        + "    pc.onconnectionstatechange=()=>{const s=pc&&pc.connectionState;if(s==='failed'||s==='closed'||s==='disconnected')fail('connection '+s)};\n"
        + "    const offer=await pc.createOffer();await pc.setLocalDescription(offer);\n"
        + "    offerId=send({type:'camera/webrtc/offer',entity_id:entity,offer:offer.sdp});\n"
        + "   }\n"
        + "   else if(m.id===offerId&&m.type==='result'&&!m.success)fail('offer refused: '+(m.error&&m.error.message));\n"
        + "   else if(m.id===offerId&&m.type==='event'){\n"
        + "    const ev=m.event;\n"
        + "    if(ev.type==='session'){session=ev.session_id;mine.forEach(sendCandidate);mine=[]}\n"
        + "    else if(ev.type==='answer'){await pc.setRemoteDescription({type:'answer',sdp:ev.answer});for(const c of theirs)await pc.addIceCandidate(c).catch(()=>{});theirs=[]}\n"
        + "    else if(ev.type==='candidate'){if(pc.remoteDescription)await pc.addIceCandidate(ev.candidate).catch(()=>{});else theirs.push(ev.candidate)}\n"
        + "    else if(ev.type==='error')fail(ev.code+': '+ev.message);\n"
        + "   }\n"
        + "  }catch(x){fail(x)}\n"
        + " };\n"
        + "}\n"
        + "</script></body></html>";

    // ---- MJPEG ----

    private void startMjpeg(final int gen) {
        generation = gen;
        final HomeAssistant.Item cam = this.cam;
        final int maxWidth = Math.max(getWidth(), cover ? 640 : getResources().getDisplayMetrics().widthPixels);
        // Only one frame waits for the screen at a time: a slow TV drops frames instead of falling behind.
        final AtomicBoolean drawing = new AtomicBoolean(false);
        Thread th = new Thread(() -> {
            Thread me = Thread.currentThread();
            while (mjpeg.get() == me) {
                try {
                    ha.stream(cam.entity, conn, (jpeg, n) -> {
                        if (mjpeg.get() != me) return false;
                        if (drawing.get()) return true;
                        final Bitmap b = HomeAssistant.decode(jpeg, n, maxWidth);
                        if (b == null) return true;
                        drawing.set(true);
                        main.post(() -> {
                            if (mjpeg.get() == me) {
                                picture.setImageBitmap(b);
                                if (!playing) {
                                    playing = true;
                                    if (listener != null) listener.playing();
                                }
                            }
                            drawing.set(false);
                        });
                        return true;
                    });
                } catch (Exception e) {
                    if (mjpeg.get() != me) return;
                    main.post(() -> {
                        if (mjpeg.get() != me) return;
                        playing = false;
                        if (listener != null) listener.trouble();
                    });
                }
                // The stream ended or failed: try again shortly, while the camera is still open.
                try { Thread.sleep(RETRY_MS); } catch (InterruptedException e) { return; }
            }
        });
        mjpeg.set(th);
        th.start();
    }

    private void stopMjpeg() {
        Thread old = mjpeg.getAndSet(null);
        final HttpURLConnection c = conn.getAndSet(null);
        if (old != null) old.interrupt();
        // Closing the connection ends the blocked read; off the main thread, since it can touch the network.
        if (c != null) new Thread(c::disconnect).start();
    }
}
