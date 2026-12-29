package PACKAGE_PLACEHOLDER;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Mezclador de samples (solo Java, sin Android). Reproduce pads con EQ de 3 bandas,
 *  reverb tipo delay con realimentacion, corte por release y clics de metronomo. */
public class NAMixer {
  public static final int MAXV = 64;
  public static final int MAXC = 16;
  public static final int MAXBLOCK = 4096;

  public final int sr;
  private final ConcurrentHashMap<Integer, float[][]> samples = new ConcurrentHashMap<Integer, float[][]>();
  private final ConcurrentLinkedQueue<Cmd> queue = new ConcurrentLinkedQueue<Cmd>();
  private final Voice[] voices = new Voice[MAXV];
  private final Click[] clicks = new Click[MAXC];
  private final Strip[] strips = new Strip[256];
  private final float[] mixL = new float[MAXBLOCK];
  private final float[] mixR = new float[MAXBLOCK];
  private long frameCounter = 0;
  public final NASynth synth;
  public final NASamp samp;
  private int vRound = 0;

  // ---- comandos (hilo del plugin -> hilo de audio) ----
  static final class Cmd {
    int type; // 1 play, 2 click, 3 stop, 4 stopAll
    int sample, key, vid;
    float vol, eqL, eqM, eqH, rv, rel, amp;
    long recvNs; double delaySec;
    boolean accent;
    int midi, tag, rt; float[] params; double rate, ls, le; boolean loop;
  }

  // ---- posicion del bucle en la que suena cada golpe grabado (la mide el propio motor de audio) ----
  private final ConcurrentLinkedQueue<int[]> hits = new ConcurrentLinkedQueue<int[]>();
  private void logHit(int rt) { logHit(rt, 0); }
  private void logHit(int rt, int extraFrames) {
    if (rt <= 0) return;
    int pos = -1;
    if (sqRun && sqLen > 0) {
      if (sqCountLeft == 0 && sqWait <= 0) pos = (sqPos + extraFrames) % sqLen;
      else {
        /* antes del tiempo 1 (cuenta o espera): se anota cuantos cuadros faltaban para que empiece el bucle,
           como -(faltan+1), para que un golpe un poco adelantado no se pierda. -1 sigue siendo "sin bucle". */
        long rem = (long) Math.max(0, sqWait) + (long) sqCountLeft * sqBeatFrames - (sqCountLeft > 0 ? sqBeatPos : 0) - extraFrames;
        pos = rem > 0 ? (int) (-(rem + 1)) : (int) (-rem % sqLen);   /* rem<=0: el golpe ya cae dentro del bucle */
      }
    }
    hits.add(new int[] { rt, pos, sqLen });
    while (hits.size() > 512) hits.poll();
  }
  /** Devuelve [rt, pos, len, rt, pos, len, ...] y vacia la lista. pos = -1 si no habia bucle sonando (cuenta previa). */
  public int[] takeHits() {
    java.util.ArrayList<int[]> l = new java.util.ArrayList<int[]>();
    int[] h;
    while ((h = hits.poll()) != null) l.add(h);
    int[] o = new int[l.size() * 3];
    for (int i = 0; i < l.size(); i++) { o[3 * i] = l.get(i)[0]; o[3 * i + 1] = l.get(i)[1]; o[3 * i + 2] = l.get(i)[2]; }
    return o;
  }

  public NAMixer(int sampleRate) {
    this.sr = sampleRate;
    this.synth = new NASynth(sampleRate);
    this.samp = new NASamp(this, sampleRate);
    for (int i = 0; i < MAXV; i++) voices[i] = new Voice();
    for (int i = 0; i < MAXC; i++) clicks[i] = new Click();
  }

  // ---- carga de samples ----
  public void loadFloat(int id, float[] l, float[] r, int srcRate) {
    if (srcRate != sr && srcRate > 0) {
      boolean mono = (r == l);
      l = resample(l, srcRate);
      r = mono ? l : resample(r, srcRate);
    }
    samples.put(id, new float[][] { l, r });
  }

  public void loadPcm16(int id, short[] data, int channels, int srcRate) {
    int n = data.length / Math.max(1, channels);
    float[] l = new float[n];
    float[] r = channels > 1 ? new float[n] : l;
    for (int i = 0; i < n; i++) {
      l[i] = data[i * channels] / 32768f;
      if (channels > 1) r[i] = data[i * channels + 1] / 32768f;
    }
    loadFloat(id, l, r, srcRate);
  }

  public boolean hasSample(int id) { return samples.containsKey(id); }
  public void removeSample(int id) { samples.remove(id); }

  private float[] resample(float[] in, int srcRate) {
    int n = (int) Math.round((double) in.length * sr / srcRate);
    float[] out = new float[Math.max(1, n)];
    double step = (double) srcRate / sr;
    for (int i = 0; i < out.length; i++) {
      double p = i * step;
      int i0 = (int) p;
      float f = (float) (p - i0);
      float a = i0 < in.length ? in[i0] : 0f;
      float b = (i0 + 1) < in.length ? in[i0 + 1] : a;
      out[i] = a + (b - a) * f;
    }
    return out;
  }

  // ---- API de comandos ----
  public void play(int sample, int key, int vid, float vol, float eqL, float eqM, float eqH, float rv, float rel, double delaySec) {
    play(sample, key, vid, vol, eqL, eqM, eqH, rv, rel, delaySec, 0);
  }
  public void play(int sample, int key, int vid, float vol, float eqL, float eqM, float eqH, float rv, float rel, double delaySec, int rt) {
    Cmd c = new Cmd(); c.rt = rt;
    c.type = 1; c.sample = sample; c.key = key & 255; c.vid = vid; c.vol = vol;
    c.eqL = eqL; c.eqM = eqM; c.eqH = eqH; c.rv = rv; c.rel = rel;
    c.recvNs = System.nanoTime(); c.delaySec = delaySec;
    queue.add(c);
  }

  public void click(boolean accent, double delaySec) {
    Cmd c = new Cmd();
    c.type = 2; c.accent = accent; c.recvNs = System.nanoTime(); c.delaySec = delaySec;
    queue.add(c);
  }

  public void synthParams(float[] p) { Cmd c = new Cmd(); c.type = 6; c.params = p; queue.add(c); }
  public void synthNoteOn(int midi, float[] p) { Cmd c = new Cmd(); c.type = 5; c.midi = midi; c.params = p; queue.add(c); }
  public void synthNoteOff(int midi) { Cmd c = new Cmd(); c.type = 7; c.midi = midi; queue.add(c); }
  public void synthAllOff() { Cmd c = new Cmd(); c.type = 8; queue.add(c); }

  public void wewaOn(int tag, int midi, int sample, double rate, boolean loop, double ls, double le, float vol, float[] p) {
    Cmd c = new Cmd(); c.type = 9; c.tag = tag; c.midi = midi; c.sample = sample; c.rate = rate; c.loop = loop; c.ls = ls; c.le = le; c.vol = vol; c.params = p; queue.add(c);
  }
  public void padOn(int tag, int sample, boolean loop, double ls, double le, float[] p) { padOn(tag, sample, loop, ls, le, p, false); }
  public void padOn(int tag, int sample, boolean loop, double ls, double le, float[] p, boolean rec) {
    Cmd c = new Cmd(); c.rt = rec ? tag : 0; c.type = 12; c.tag = tag; c.sample = sample; c.loop = loop; c.ls = ls; c.le = le; c.params = p; queue.add(c);
  }
  public void tagCmd(int type, int tag) { Cmd c = new Cmd(); c.type = type; c.tag = tag; queue.add(c); } // 10 wewa suelta, 11 wewa rapida, 13 pad suelta, 14 pad rapida, 15 todo

  public void stop(int vid) { Cmd c = new Cmd(); c.type = 3; c.vid = vid; queue.add(c); }
  public void stopAll() { Cmd c = new Cmd(); c.type = 4; queue.add(c); }
  public long getFrameCounter() { return frameCounter; }

  // ---- render (hilo de audio). out = estereo intercalado ----
  public void render(float[] out, int frames) {
    if (frames > MAXBLOCK) frames = MAXBLOCK;
    long blockNs = System.nanoTime();
    Cmd c;
    while ((c = queue.poll()) != null) apply(c, blockNs);
    renderBlock(out, frames);
  }

  /** Version para pruebas: los comandos llevan el instante relativo al inicio del bloque. */
  public void renderAt(float[] out, int frames, long blockNs) {
    Cmd c;
    while ((c = queue.poll()) != null) apply(c, blockNs);
    renderBlock(out, frames);
  }

  private void apply(Cmd c, long blockNs) {
    if (c.type == 5) { synth.noteOn(c.midi, c.params); return; }
    if (c.type == 6) { synth.setParams(c.params); return; }
    if (c.type == 7) { synth.noteOff(c.midi); return; }
    if (c.type == 8) { synth.allOff(); return; }
    if (c.type >= 9 && c.type <= 15) {
      if (c.type == 9) { float[][] sm = samples.get(c.sample); if (sm != null) synth.noteOnSample(c.tag, c.midi, sm, c.rate, c.loop, c.ls, c.le, c.vol, c.params); }
      else if (c.type == 10) synth.noteOffTag(c.tag);
      else if (c.type == 11) synth.fastTag(c.tag);
      else if (c.type == 12) { float[][] sm = samples.get(c.sample); if (sm != null) { samp.noteOn(c.tag, sm, c.loop, c.ls, c.le, c.params); logHit(c.rt); } }
      else if (c.type == 13) samp.noteOff(c.tag);
      else if (c.type == 14) { samp.stop(c.tag); synth.fastTag(c.tag); }
      else if (c.type == 15) { samp.stopAll(); synth.allOff(); }
      return;
    }
    if (c.type >= 20 && c.type <= 24) { applySeq(c, blockNs); return; }
    if (c.type == 1) {
      float[][] s = samples.get(c.sample);
      if (s == null) return;
      Strip st = strips[c.key];
      if (st == null) { st = new Strip(sr); strips[c.key] = st; }
      st.setParams(c.vol, c.eqL, c.eqM, c.eqH, c.rv);
      int w1 = waitFrames(c, blockNs);
      choke(c.key, w1);
      startVoice(s, st, c.vid, 1f, c.rel, w1);
      logHit(c.rt, w1);
    } else if (c.type == 2) {
      startClick(c.accent, waitFrames(c, blockNs));
    } else if (c.type == 3) {
      int fl = Math.max(8, (int) (sr * 0.003));
      for (int i = 0; i < MAXV; i++) {
        Voice v = voices[i];
        if (v.active && v.vid == c.vid && v.fadeLeft < 0) { v.fadeLeft = fl; v.fadeLen = fl; }
      }
    } else if (c.type == 4) {
      int fl = Math.max(8, (int) (sr * 0.003));
      for (int i = 0; i < MAXV; i++) {
        Voice v = voices[i];
        if (v.active && v.fadeLeft < 0) { v.fadeLeft = fl; v.fadeLen = fl; }
      }
    }
  }

  /** Grupos de corte (como una bateria de verdad): dentro de un grupo, un golpe calla a los demas.
   *  Hi-hat cerrado/pedal/abierto, silbato corto/largo, guiro corto/largo, cuica muda/abierta, triangulo mudo/abierto. */
  private static final int[][] CHOKE = { {42, 44, 46}, {71, 72}, {73, 74}, {78, 79}, {80, 81} };
  /** key = nota que acaba de entrar, wait = cuadros (dentro de este bloque) hasta que suena. Las voces del mismo grupo se desvanecen justo en ese instante. */
  private void choke(int key, int wait) {
    int[] grp = null;
    for (int[] g : CHOKE) for (int k : g) if (k == key) grp = g;
    if (grp == null) return;
    for (int i = 0; i < MAXV; i++) {
      Voice v = voices[i];
      if (!v.active || v.pitched || v.fadeLeft >= 0 || v.cutIn >= 0) continue;
      int vk = v.vid >= 100000 ? v.vid - 100000 : v.vid;   // en vivo el vid es la nota; del secuenciador, 100000 + nota
      if (vk == key) continue;                              // la misma nota se vuelve a golpear, no se calla a si misma
      boolean in = false;
      for (int k : grp) if (k == vk) in = true;
      if (!in || v.wait > wait) continue;
      v.cutIn = Math.max(0, wait - v.wait);
    }
  }

  private void startVoice(float[][] s, Strip st, int vid, float gain, float rel, int wait) {
    Voice v = pickVoice();
    v.l = s[0]; v.r = s[1]; v.len = s[0].length; v.pos = 0; v.gain = gain; v.pitched = false;
    v.limit = (rel > 0 && rel < 0.99f) ? Math.max(1, (int) (v.len * rel)) : v.len;
    v.wait = wait;
    v.fadeLeft = -1; v.cutIn = -1; v.vid = vid; v.strip = st; v.active = true; v.order = ++vRound;
  }

  /** Nota con tono: rate = velocidad de lectura, dur = segundos que se sostiene, ls/le = loop en segundos (0 = sin loop). */
  private void startPitched(float[][] s, Strip st, int vid, float gain, double rate, double durSec, double lsSec, double leSec, int wait) {
    Voice v = pickVoice();
    v.l = s[0]; v.r = s[1]; v.len = s[0].length; v.pos = 0; v.gain = gain; v.pitched = true;
    v.fpos = 0; v.rate = rate;
    v.ls = 0; v.le = 0;
    if (leSec > lsSec && leSec > 0) {
      int a = (int) Math.round(lsSec * sr), b = (int) Math.round(leSec * sr);
      if (b > v.len) b = v.len;
      if (b - a > 8) { v.ls = Math.max(0, a); v.le = b; }
    }
    v.hold = Math.max(1, (int) Math.round(durSec * sr));
    v.relFrames = Math.max(8, (int) (sr * 0.10));
    v.limit = v.len; v.wait = wait;
    v.fadeLeft = -1; v.cutIn = -1; v.vid = vid; v.strip = st; v.active = true; v.order = ++vRound;
  }

  private void startClick(boolean accent, int wait) {
    for (int i = 0; i < MAXC; i++) {
      Click k = clicks[i];
      if (!k.active) {
        k.active = true; k.t = 0; k.phase = 0; k.freq = accent ? 1200.0 : 800.0;
        k.amp = accent ? 0.5 : 0.25; k.wait = wait;
        break;
      }
    }
  }

  private int waitFrames(Cmd c, long blockNs) {
    double ns = (double) (c.recvNs - blockNs) + c.delaySec * 1e9;
    long f = Math.round(ns * sr / 1e9);
    return f < 0 ? 0 : (int) Math.min(f, 10L * sr);
  }

  private Voice pickVoice() {
    Voice best = null;
    for (int i = 0; i < MAXV; i++) { if (!voices[i].active) return voices[i]; }
    for (int i = 0; i < MAXV; i++) { if (best == null || voices[i].order < best.order) best = voices[i]; }
    return best;
  }

  private void renderBlock(float[] out, int frames) {
    for (int i = 0; i < frames; i++) { mixL[i] = 0f; mixR[i] = 0f; }
    seqBlock(frames);
    // voces -> tira de su pad
    for (int vi = 0; vi < MAXV; vi++) {
      Voice v = voices[vi];
      if (!v.active) continue;
      Strip st = v.strip;
      st.touched = true;
      int i = 0;
      if (v.wait > 0) { int sk = Math.min(v.wait, frames); v.wait -= sk; i = sk; }
      for (; i < frames; i++) {
        if (v.pitched) {
          if (v.hold == 0 && v.fadeLeft < 0) { v.fadeLeft = v.relFrames; v.fadeLen = v.relFrames; }
          if (v.hold > 0) v.hold--;
          int i0 = (int) v.fpos;
          if (i0 >= v.len - 1 && v.le == 0) { v.active = false; break; }
          float fr = (float) (v.fpos - i0);
          int i1 = i0 + 1;
          if (v.le > 0 && i1 >= v.le) i1 = v.ls + (i1 - v.le);
          if (i1 >= v.len) i1 = v.len - 1;
          float sl = v.l[i0] + (v.l[i1] - v.l[i0]) * fr, sr2 = v.r[i0] + (v.r[i1] - v.r[i0]) * fr;
          float gp = v.gain;
          if (v.fadeLeft >= 0) {
            if (v.fadeLeft == 0) { v.active = false; break; }
            gp *= (float) v.fadeLeft / v.fadeLen;
            v.fadeLeft--;
          }
          st.dryL[i] += sl * gp; st.dryR[i] += sr2 * gp;
          v.fpos += v.rate;
          if (v.le > 0 && v.fpos >= v.le) v.fpos -= (v.le - v.ls);
          continue;
        }
        if (v.cutIn >= 0) {   // corte de grupo: a partir de aqui se desvanece en 5 ms
          if (v.cutIn == 0) { if (v.fadeLeft < 0) { int f5 = Math.max(8, (int) (sr * 0.005)); v.fadeLeft = f5; v.fadeLen = f5; } v.cutIn = -1; }
          else v.cutIn--;
        }
        if (v.pos >= v.limit || v.pos >= v.len) { v.active = false; break; }
        float g = v.gain;
        int fl = Math.max(8, (int) (sr * 0.002));
        int toEnd = v.limit - v.pos;
        if (v.limit < v.len && toEnd < fl) g = (float) toEnd / fl;
        if (v.fadeLeft >= 0) {
          if (v.fadeLeft == 0) { v.active = false; break; }
          g *= (float) v.fadeLeft / v.fadeLen;
          v.fadeLeft--;
        }
        st.dryL[i] += v.l[v.pos] * g;
        st.dryR[i] += v.r[v.pos] * g;
        v.pos++;
      }
    }
    for (int si = 0; si < strips.length; si++) {
      Strip st = strips[si];
      if (st == null) continue;
      if (st.touched) { st.tail = st.rv > 0 ? 4 * sr : 0; st.touched = false; st.processed = true; }
      else if (st.tail > 0) { st.tail -= frames; st.processed = true; }
      else { st.processed = false; }
      if (st.processed) st.process(frames, mixL, mixR);
    }
    // clics
    for (int ci = 0; ci < MAXC; ci++) {
      Click k = clicks[ci];
      if (!k.active) continue;
      int i = 0;
      if (k.wait > 0) { int sk = Math.min(k.wait, frames); k.wait -= sk; i = sk; }
      double step = 2.0 * Math.PI * k.freq / sr;
      for (; i < frames; i++) {
        double tt = k.t / (double) sr;
        if (tt >= 0.07) { k.active = false; break; }
        double g = k.amp * Math.pow(0.001 / k.amp, Math.min(tt, 0.06) / 0.06);
        float s = (float) (Math.sin(k.phase) * g);
        mixL[i] += s; mixR[i] += s;
        k.phase += step; k.t++;
      }
    }
    synth.render(mixL, mixR, frames);
    samp.render(mixL, mixR, frames);
    for (int i = 0; i < frames; i++) {
      float a = mixL[i], b = mixR[i];
      out[2 * i] = a > 1f ? 1f : (a < -1f ? -1f : a);
      out[2 * i + 1] = b > 1f ? 1f : (b < -1f ? -1f : b);
    }
    frameCounter += frames;
  }

  // ================= SECUENCIADOR NATIVO (reloj exacto por cuadro de audio) =================
  // Un patron en bucle: eventos (tiempo, tipo, sample, tecla, volumen). El reloj es el contador de cuadros
  // del audio, no el del navegador, asi que no se descuadra.
  private int[] sqF = new int[0], sqKind = new int[0], sqS = new int[0], sqKey = new int[0];
  private float[] sqV = new float[0], sqRate = new float[0], sqDur = new float[0], sqLs = new float[0], sqLe = new float[0];
  private int sqLen = 0, sqPos = 0, sqIdx = 0, sqWait = 0;
  private boolean sqRun = false;
  private int sqCountLeft = 0, sqCountTotal = 0, sqBeatFrames = 1, sqBeatPos = 0, sqBarBeats = 4;
  // cola de patrones: el siguiente entra exactamente en el limite de compas, sin cortar lo que suena
  static final class Pat {
    int[] f, k, s, key; float[] v, r, d, ls, le; int len; boolean end;
  }
  private final java.util.ArrayDeque<Pat> sqQ = new java.util.ArrayDeque<Pat>();
  private boolean sqEnd = false, sqEnded = false;
  private int sqGen = 0;

  /** e = [tiempoSeg, tipo(0 golpe,1 clic,2 clic acento,3 nota con tono), sample, tecla, volumen, rate, durSeg, loopIniSeg, loopFinSeg] repetido. */
  public void seqLoad(double lenSec, float[] e) { seqLoad(lenSec, e, false); }
  public void seqLoad(double lenSec, float[] e, boolean endAfter) {
    Cmd c = new Cmd(); c.type = 20; c.rate = lenSec; c.params = e; c.key = endAfter ? 1 : 0; queue.add(c);
  }
  public void seqStart(double delaySec, int countBeats, double beatSec) { seqStart(delaySec, countBeats, beatSec, 4); }
  /** beatsPerBar = cuantos pulsos de 'beatSec' dura un compas (4 en 4/4, 3 en 3/4, 2 en 6/8...). */
  public void seqStart(double delaySec, int countBeats, double beatSec, int beatsPerBar) {
    Cmd c = new Cmd(); c.type = 21; c.recvNs = System.nanoTime(); c.delaySec = delaySec; c.key = countBeats; c.ls = beatSec; c.sample = Math.max(1, beatsPerBar); queue.add(c);
  }
  public void seqStop() { Cmd c = new Cmd(); c.type = 22; queue.add(c); }
  /** Pone en la cola el patron que sigue (se toca al llegar al siguiente compas). endAfter = al terminar se detiene (final). */
  public void seqQueue(double lenSec, float[] e, boolean endAfter) {
    Cmd c = new Cmd(); c.type = 23; c.rate = lenSec; c.params = e; c.key = endAfter ? 1 : 0; queue.add(c);
  }
  public void seqQClear() { Cmd c = new Cmd(); c.type = 24; queue.add(c); }
  public int seqGen() { return sqGen; }
  public int seqLenFrames() { return sqLen; }
  public boolean seqEnded() { return sqEnded; }
  public boolean seqRunning() { return sqRun; }
  public int seqPosFrames() { return sqPos; }

  private Pat parsePat(Cmd c) {
    final int ST = 9;
    int n = c.params == null ? 0 : c.params.length / ST;
    Integer[] ord = new Integer[n];
    int[] f = new int[n];
    for (int i = 0; i < n; i++) { ord[i] = i; f[i] = (int) Math.round(c.params[i * ST] * sr); }
    final int[] ff = f;
    java.util.Arrays.sort(ord, new java.util.Comparator<Integer>() {
      public int compare(Integer a, Integer b) { return ff[a] != ff[b] ? (ff[a] < ff[b] ? -1 : 1) : (a < b ? -1 : 1); }
    });
    Pat p = new Pat();
    p.f = new int[n]; p.k = new int[n]; p.s = new int[n]; p.key = new int[n];
    p.v = new float[n]; p.r = new float[n]; p.d = new float[n]; p.ls = new float[n]; p.le = new float[n];
    for (int i = 0; i < n; i++) {
      int o = ord[i], b = o * ST;
      p.f[i] = f[o]; p.k[i] = (int) c.params[b + 1]; p.s[i] = (int) c.params[b + 2];
      p.key[i] = (int) c.params[b + 3]; p.v[i] = c.params[b + 4];
      p.r[i] = c.params[b + 5]; p.d[i] = c.params[b + 6]; p.ls[i] = c.params[b + 7]; p.le[i] = c.params[b + 8];
    }
    p.len = Math.max(1, (int) Math.round(c.rate * sr));
    return p;
  }
  private void installPat(Pat p) {
    sqF = p.f; sqKind = p.k; sqS = p.s; sqKey = p.key; sqV = p.v; sqRate = p.r; sqDur = p.d; sqLs = p.ls; sqLe = p.le; sqLen = p.len;
  }

  private void applySeq(Cmd c, long blockNs) {
    if (c.type == 20) {
      Pat p = parsePat(c);
      installPat(p); sqEnd = c.key == 1;
      if (sqPos >= sqLen) sqPos = 0;
      int i = 0; while (i < sqF.length && sqF[i] < sqPos) i++;
      sqIdx = i;
    } else if (c.type == 23) {
      Pat p = parsePat(c); p.end = c.key == 1; sqQ.add(p);
    } else if (c.type == 24) {
      sqQ.clear();
    } else if (c.type == 21) {
      sqWait = waitFrames(c, blockNs);
      sqPos = 0; sqIdx = 0; sqBeatPos = 0; sqQ.clear(); sqGen = 0; sqEnded = false;
      sqCountTotal = Math.max(0, c.key); sqCountLeft = sqCountTotal;
      sqBeatFrames = Math.max(1, (int) Math.round(c.ls * sr));
      sqBarBeats = c.sample > 0 ? c.sample : 4;
      sqRun = true;
    } else if (c.type == 22) {
      sqRun = false; sqCountLeft = 0; sqQ.clear();
    }
  }

  private void seqFire(int i, int wait) {
    if (sqKind[i] == 3) {
      float[][] s = samples.get(sqS[i]);
      if (s == null) return;
      int key = 128 + (sqKey[i] & 127);
      Strip st = strips[key];
      if (st == null) { st = new Strip(sr); strips[key] = st; st.setParams(1f, 0f, 0f, 0f, 0f); }
      startPitched(s, st, 100000 + sqKey[i], sqV[i], sqRate[i], sqDur[i], sqLs[i], sqLe[i], wait);
    } else if (sqKind[i] == 0) {
      float[][] s = samples.get(sqS[i]);
      if (s == null) return;
      int key = 128 + (sqKey[i] & 127);
      Strip st = strips[key];
      if (st == null) { st = new Strip(sr); strips[key] = st; st.setParams(1f, 0f, 0f, 0f, 0f); }
      choke(sqKey[i] & 127, wait);
      startVoice(s, st, 100000 + sqKey[i], sqV[i], 1f, wait);
    } else {
      startClick(sqKind[i] == 2, wait);
    }
  }

  private void seqBlock(int frames) {
    if (!sqRun) return;
    int off = 0;
    if (sqWait > 0) { int sk = Math.min(sqWait, frames); sqWait -= sk; off = sk; }
    int remain = frames - off;
    while (remain > 0) {
      if (sqCountLeft > 0) {
        if (sqBeatPos == 0) startClick(sqCountLeft == sqCountTotal, off);
        int n = Math.min(remain, sqBeatFrames - sqBeatPos);
        sqBeatPos += n; off += n; remain -= n;
        if (sqBeatPos >= sqBeatFrames) { sqBeatPos = 0; sqCountLeft--; }
        continue;
      }
      if (sqLen <= 0) return;
      int n = Math.min(remain, sqLen - sqPos);
      int bar = sqBeatFrames * sqBarBeats;
      if (!sqQ.isEmpty() && bar > 0) { int toBar = bar - (sqPos % bar); if (toBar < n) n = toBar; }   // con algo en la cola se corta el bloque en cada limite de compas
      while (sqIdx < sqF.length && sqF[sqIdx] < sqPos + n) {
        if (sqF[sqIdx] >= sqPos) seqFire(sqIdx, off + (sqF[sqIdx] - sqPos));
        sqIdx++;
      }
      sqPos += n; off += n; remain -= n;
      boolean wrap = sqPos >= sqLen;
      if (wrap) { sqPos = 0; sqIdx = 0; }
      if (wrap || (bar > 0 && sqPos % bar == 0)) {
        if (!sqQ.isEmpty()) {
          Pat p = sqQ.poll(); installPat(p); sqEnd = p.end; sqPos = 0; sqIdx = 0; sqGen++;
        } else if (wrap && sqEnd) { sqRun = false; sqEnded = true; return; }     // el final termino: se detiene
      }
    }
  }

  // ---------------- clases internas ----------------
  static final class Voice {
    float[] l, r; int len, pos, limit, wait, fadeLeft = -1, fadeLen, vid, order, cutIn = -1; boolean active; Strip strip; float gain = 1f;
    boolean pitched; double fpos, rate = 1.0; int ls, le, hold, relFrames;
  }

  static final class Click { boolean active; int wait; long t; double phase, freq, amp; }

  static final class Biquad {
    double b0 = 1, b1, b2, a1, a2; double z1L, z2L, z1R, z2R;
    void set(int type, double fs, double f0, double gainDb, double q) {
      // type 0 lowshelf, 1 peaking, 2 highshelf (formulas RBJ, igual que Web Audio)
      double A = Math.pow(10.0, gainDb / 40.0);
      double w0 = 2 * Math.PI * f0 / fs;
      double cw = Math.cos(w0), sw = Math.sin(w0);
      double n0, n1, n2, d0, d1, d2;
      if (type == 1) {
        double alpha = sw / (2 * q);
        n0 = 1 + alpha * A; n1 = -2 * cw; n2 = 1 - alpha * A;
        d0 = 1 + alpha / A; d1 = -2 * cw; d2 = 1 - alpha / A;
      } else {
        double alpha = sw / 2.0 * Math.sqrt(2.0); // pendiente S=1
        double sq = 2 * Math.sqrt(A) * alpha;
        if (type == 0) {
          n0 = A * ((A + 1) - (A - 1) * cw + sq);
          n1 = 2 * A * ((A - 1) - (A + 1) * cw);
          n2 = A * ((A + 1) - (A - 1) * cw - sq);
          d0 = (A + 1) + (A - 1) * cw + sq;
          d1 = -2 * ((A - 1) + (A + 1) * cw);
          d2 = (A + 1) + (A - 1) * cw - sq;
        } else {
          n0 = A * ((A + 1) + (A - 1) * cw + sq);
          n1 = -2 * A * ((A - 1) + (A + 1) * cw);
          n2 = A * ((A + 1) + (A - 1) * cw - sq);
          d0 = (A + 1) - (A - 1) * cw + sq;
          d1 = 2 * ((A - 1) - (A + 1) * cw);
          d2 = (A + 1) - (A - 1) * cw - sq;
        }
      }
      b0 = n0 / d0; b1 = n1 / d0; b2 = n2 / d0; a1 = d1 / d0; a2 = d2 / d0;
    }
    void reset() { z1L = 0; z2L = 0; z1R = 0; z2R = 0; }
    /** mode 0 pasa-bajos, 1 pasa-altos (Q en dB, como Web Audio), 2 pasa-banda (Q lineal). */
    void setFilter(int mode, double fs, double f0, double q) {
      double nyq = fs * 0.5;
      if (!(f0 == f0)) f0 = 350;
      if (f0 > nyq * 0.998) f0 = nyq * 0.998;
      if (f0 < 1) f0 = 1;
      double w0 = 2 * Math.PI * f0 / fs, cw = Math.cos(w0), sw = Math.sin(w0);
      double alpha, n0, n1, n2;
      if (mode == 2) {
        double qq = q < 1e-4 ? 1e-4 : q;
        alpha = sw / (2 * qq);
        n0 = alpha; n1 = 0; n2 = -alpha;
      } else {
        double ql = Math.pow(10.0, q / 20.0);
        alpha = sw / (2 * ql);
        if (mode == 0) { n0 = (1 - cw) / 2; n1 = 1 - cw; n2 = (1 - cw) / 2; }
        else { n0 = (1 + cw) / 2; n1 = -(1 + cw); n2 = (1 + cw) / 2; }
      }
      double d0 = 1 + alpha, d1 = -2 * cw, d2 = 1 - alpha;
      b0 = n0 / d0; b1 = n1 / d0; b2 = n2 / d0; a1 = d1 / d0; a2 = d2 / d0;
    }
    void setHighpass(double fs, double f0, double qDb) { setFilter(1, fs, f0, qDb); }
    float runL(float x) { double y = b0 * x + z1L; z1L = b1 * x - a1 * y + z2L; z2L = b2 * x - a2 * y; return (float) y; }
    float runR(float x) { double y = b0 * x + z1R; z1R = b1 * x - a1 * y + z2R; z2R = b2 * x - a2 * y; return (float) y; }
  }

  static final class Strip {
    final int sr; final float[] dryL = new float[MAXBLOCK], dryR = new float[MAXBLOCK];
    final Biquad lo = new Biquad(), mid = new Biquad(), hi = new Biquad();
    float vol = 1f, eqL = 0f, eqM = 0f, eqH = 0f, rv = 0f; boolean init = false;
    final float[] dlL, dlR; int dIdx = 0; final int dLen;
    final float[] hL = new float[128], hR = new float[128]; int hIdx = 0; // Web Audio agrega 128 muestras al lazo de realimentacion
    boolean touched, processed; int tail;
    Strip(int sr) { this.sr = sr; dLen = Math.max(1, (int) Math.round(0.06 * sr)); dlL = new float[dLen]; dlR = new float[dLen]; }
    boolean live() { return touched || tail > 0; }
    void setParams(float v, float l, float m, float h, float r) {
      vol = v; rv = r;
      if (!init || l != eqL) lo.set(0, sr, 200, l, 1);
      if (!init || m != eqM) mid.set(1, sr, 1000, m, 1);
      if (!init || h != eqH) hi.set(2, sr, 4000, h, 1);
      eqL = l; eqM = m; eqH = h; init = true;
    }
    void clear(int n) { for (int i = 0; i < n; i++) { dryL[i] = 0f; dryR[i] = 0f; } }
    void process(int n, float[] outL, float[] outR) {
      float wet = Math.min(rv, 1f), fb = Math.min(rv * 0.5f, 0.85f);
      boolean useRv = rv > 0f || tail > 0;
      for (int i = 0; i < n; i++) {
        float xl = dryL[i], xr = dryR[i]; dryL[i] = 0f; dryR[i] = 0f;
        float l = hi.runL(mid.runL(lo.runL(xl)));
        float r = hi.runR(mid.runR(lo.runR(xr)));
        float yl = 0f, yr = 0f;
        if (useRv) {
          yl = dlL[dIdx]; yr = dlR[dIdx];
          float ql = hL[hIdx], qr = hR[hIdx]; hL[hIdx] = yl; hR[hIdx] = yr;
          hIdx++; if (hIdx >= 128) hIdx = 0;
          dlL[dIdx] = xl * wet + fb * ql; dlR[dIdx] = xr * wet + fb * qr;
          dIdx++; if (dIdx >= dLen) dIdx = 0;
        }
        outL[i] += (l + yl) * vol;
        outR[i] += (r + yr) * vol;
      }
    }
  }
}

