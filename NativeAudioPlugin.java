package PACKAGE_PLACEHOLDER;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.util.Base64;
import androidx.activity.result.ActivityResult;
import com.getcapacitor.annotation.ActivityCallback;
import java.io.OutputStream;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.util.HashMap;
import java.util.Map;

@CapacitorPlugin(name = "NativeAudio")
public class NativeAudioPlugin extends Plugin {
  private NativeAudioEngine eng;
  private final Map<Integer, Pend> pend = new HashMap<Integer, Pend>();

  private static class Pend { short[] data; int off; int sr; int ch; }

  private JSObject info(boolean ok) {
    JSObject o = new JSObject();
    o.put("ok", ok);
    if (eng != null) {
      o.put("sr", eng.sr);
      o.put("burst", eng.burst);
      o.put("mult", eng.getMult());
      o.put("auto", eng.getAuto());
      o.put("lat", Math.round(eng.latencyMs() * 10.0) / 10.0);
      o.put("under", eng.getUnderruns());
      o.put("err", eng.getError());
    }
    return o;
  }

  @PluginMethod
  public void init(PluginCall call) {
    try {
      if (eng == null) eng = new NativeAudioEngine(getContext());
      eng.setMult(call.getInt("mult", 2));
      eng.setAuto(call.getBoolean("auto", true));
      boolean ok = eng.start();
      call.resolve(info(ok));
    } catch (Throwable t) {
      JSObject o = new JSObject();
      o.put("ok", false);
      o.put("err", String.valueOf(t));
      call.resolve(o);
    }
  }

  @PluginMethod
  public void getInfo(PluginCall call) { call.resolve(info(eng != null && eng.isRunning())); }

  @PluginMethod
  public void setMult(PluginCall call) {
    if (eng != null) eng.setMult(call.getInt("mult", 2));
    call.resolve(info(eng != null && eng.isRunning()));
  }

  @PluginMethod
  public void setAuto(PluginCall call) {
    if (eng != null) eng.setAuto(call.getBoolean("auto", true));
    call.resolve(info(eng != null && eng.isRunning()));
  }

  @PluginMethod
  public void sampleBegin(PluginCall call) {
    Pend p = new Pend();
    int frames = call.getInt("frames", 0);
    p.ch = Math.max(1, Math.min(2, call.getInt("ch", 1)));
    p.sr = call.getInt("sr", 48000);
    p.data = new short[frames * p.ch];
    p.off = 0;
    synchronized (pend) { pend.put(call.getInt("id", 0), p); }
    call.resolve();
  }

  @PluginMethod
  public void sampleChunk(PluginCall call) {
    Pend p;
    synchronized (pend) { p = pend.get(call.getInt("id", 0)); }
    if (p == null) { call.reject("sin inicio"); return; }
    byte[] b = Base64.decode(call.getString("data", ""), Base64.NO_WRAP);
    int n = b.length / 2;
    for (int i = 0; i < n && p.off < p.data.length; i++) {
      p.data[p.off++] = (short) ((b[2 * i] & 0xff) | (b[2 * i + 1] << 8));
    }
    call.resolve();
  }

  @PluginMethod
  public void sampleEnd(PluginCall call) {
    int id = call.getInt("id", 0);
    Pend p;
    synchronized (pend) { p = pend.remove(id); }
    if (p == null || eng == null) { call.reject("sin datos"); return; }
    eng.mixer.loadPcm16(id, p.data, p.ch, p.sr);
    call.resolve();
  }

  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void play(PluginCall call) {
    if (eng == null) return;
    eng.mixer.play(
        call.getInt("s", 0), call.getInt("k", 0), call.getInt("vid", 0),
        call.getFloat("v", 1f), call.getFloat("l", 0f), call.getFloat("m", 0f), call.getFloat("h", 0f),
        call.getFloat("rv", 0f), call.getFloat("rel", 1f), call.getDouble("d", 0.0) / 1000.0, call.getInt("rt", 0));
  }

  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void click(PluginCall call) {
    if (eng == null) return;
    eng.mixer.click(call.getBoolean("a", false), call.getDouble("d", 0.0) / 1000.0);
  }

  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void stopVoice(PluginCall call) {
    if (eng != null) eng.mixer.stop(call.getInt("vid", 0));
  }

  private float[] arr(PluginCall call) {
    float[] p = new float[NASynth.NP];
    org.json.JSONArray a = call.getArray("p");
    if (a != null) for (int i = 0; i < p.length && i < a.length(); i++) p[i] = (float) a.optDouble(i, 0);
    return p;
  }

  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void synthParams(PluginCall call) {
    if (eng == null) return;
    float[] p = arr(call);
    eng.mixer.synth.prepareReverb(p[NASynth.P_FX_REV]);
    eng.mixer.synthParams(p);
  }

  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void synthNoteOn(PluginCall call) {
    if (eng == null) return;
    float[] p = arr(call);
    eng.mixer.synthNoteOn(call.getInt("n", 60), p);
  }

  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void synthNoteOff(PluginCall call) {
    if (eng != null) eng.mixer.synthNoteOff(call.getInt("n", 60));
  }

  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void synthAllOff(PluginCall call) {
    if (eng != null) eng.mixer.synthAllOff();
  }

  private float[] arr2(PluginCall call, String name, int n) {
    float[] p = new float[n];
    org.json.JSONArray a = call.getArray(name);
    if (a != null) for (int i = 0; i < n && i < a.length(); i++) p[i] = (float) a.optDouble(i, 0);
    return p;
  }

  /** Nota de un pad con WEWA: la muestra pasa por la cadena completa del sintetizador. */
  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void wewaOn(PluginCall call) {
    if (eng == null) return;
    float[] p = arr(call);
    eng.mixer.synth.prepareReverb(p[NASynth.P_FX_REV]);
    eng.mixer.wewaOn(call.getInt("tag", 0), call.getInt("n", 60), call.getInt("s", 0), call.getDouble("rate", 1.0),
        call.getBoolean("loop", false), call.getDouble("ls", 0.0), call.getDouble("le", 0.0), call.getFloat("vol", 1f), p);
  }

  /** Nota de un pad normal (SF2 / WAV) con los efectos del pad. */
  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void padOn(PluginCall call) {
    if (eng == null) return;
    eng.mixer.padOn(call.getInt("tag", 0), call.getInt("s", 0), call.getBoolean("loop", false),
        call.getDouble("ls", 0.0), call.getDouble("le", 0.0), arr2(call, "p", 15), call.getBoolean("rec", false));
  }

  /** Posicion del bucle (en cuadros de audio) en la que sono cada golpe marcado con rt/rec: h = [rt, pos, len, ...]. */
  @PluginMethod
  public void takeHits(PluginCall call) {
    JSObject o = new JSObject();
    org.json.JSONArray a = new org.json.JSONArray();
    if (eng != null) { int[] h = eng.mixer.takeHits(); for (int i = 0; i < h.length; i++) a.put(h[i]); }
    o.put("h", a);
    call.resolve(o);
  }

  /** type: 10 wewa suelta, 11 wewa rapida, 13 pad suelta, 14 pad rapida, 15 todo. */
  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void padCmd(PluginCall call) {
    if (eng != null) eng.mixer.tagCmd(call.getInt("type", 15), call.getInt("tag", 0));
  }

  /** Patron del secuenciador. len = segundos del bucle; e = [tiempoSeg, tipo, sample, tecla, vol] repetido. */
  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void seqLoad(PluginCall call) {
    if (eng == null) return;
    org.json.JSONArray a = call.getArray("e");
    int n = a == null ? 0 : a.length();
    float[] e = new float[n];
    for (int i = 0; i < n; i++) e[i] = (float) a.optDouble(i, 0);
    eng.mixer.seqLoad(call.getDouble("len", 1.0), e, call.getBoolean("end", false));
  }

  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void seqQueue(PluginCall call) {
    if (eng == null) return;
    org.json.JSONArray a = call.getArray("e");
    int n = a == null ? 0 : a.length();
    float[] e = new float[n];
    for (int i = 0; i < n; i++) e[i] = (float) a.optDouble(i, 0);
    eng.mixer.seqQueue(call.getDouble("len", 1.0), e, call.getBoolean("end", false));
  }

  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void seqQClear(PluginCall call) {
    if (eng != null) eng.mixer.seqQClear();
  }

  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void seqStart(PluginCall call) {
    if (eng == null) return;
    eng.mixer.seqStart(call.getDouble("delay", 0.05), call.getInt("count", 0), call.getDouble("beat", 0.5), call.getInt("bb", 4));
  }

  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void seqStop(PluginCall call) {
    if (eng != null) eng.mixer.seqStop();
  }

  @PluginMethod
  public void seqInfo(PluginCall call) {
    JSObject o = new JSObject();
    o.put("run", eng != null && eng.mixer.seqRunning());
    o.put("pos", eng == null ? 0 : eng.mixer.seqPosFrames());
    o.put("len", eng == null ? 0 : eng.mixer.seqLenFrames());
    o.put("gen", eng == null ? 0 : eng.mixer.seqGen());
    o.put("ended", eng != null && eng.mixer.seqEnded());
    call.resolve(o);
  }

  @PluginMethod(returnType = PluginMethod.RETURN_NONE)
  public void stopAll(PluginCall call) {
    if (eng != null) eng.mixer.stopAll();
  }

  @Override
  protected void handleOnPause() {
    super.handleOnPause();
    if (eng != null) eng.stop();
  }

  /* Guardar un archivo donde la persona quiera (selector de Android). JS manda name, mime y data (base64). */
  @PluginMethod
  public void saveFile(PluginCall call) {
    try {
      String name = call.getString("name", "estilo.bin");
      String mime = call.getString("mime", "application/octet-stream");
      if (call.getString("data") == null) { call.reject("sin datos"); return; }
      Intent it = new Intent(Intent.ACTION_CREATE_DOCUMENT);
      it.addCategory(Intent.CATEGORY_OPENABLE);
      it.setType(mime);
      it.putExtra(Intent.EXTRA_TITLE, name);
      startActivityForResult(call, it, "saveFileResult");
    } catch (Exception e) {
      call.reject(String.valueOf(e.getMessage()));
    }
  }

  @ActivityCallback
  private void saveFileResult(PluginCall call, ActivityResult result) {
    if (call == null) return;
    JSObject o = new JSObject();
    try {
      if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
        o.put("ok", false);
        call.resolve(o);
        return;
      }
      Uri u = result.getData().getData();
      byte[] b = Base64.decode(call.getString("data"), Base64.DEFAULT);
      OutputStream os = getContext().getContentResolver().openOutputStream(u);
      if (os == null) { call.reject("no se pudo abrir el archivo"); return; }
      os.write(b);
      os.close();
      o.put("ok", true);
      call.resolve(o);
    } catch (Exception e) {
      call.reject(String.valueOf(e.getMessage()));
    }
  }

  @Override
  protected void handleOnResume() {
    super.handleOnResume();
    if (eng != null) eng.start();
  }

  @Override
  protected void handleOnDestroy() {
    super.handleOnDestroy();
    if (eng != null) eng.stop();
  }
}

