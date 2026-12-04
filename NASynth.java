package PACKAGE_PLACEHOLDER;

import java.util.HashMap;
import java.util.Random;

/** Sintetizador SY1 en Java: mismo grafo de audio que el sintetizador en Web Audio. */
public class NASynth {
  // ---- indices del arreglo de parametros (igual orden en el JS) ----
  public static final int P_OSCA_SHAPE = 0, P_OSCA_PULSE = 1, P_OSCB_SHAPE = 2, P_OSCB_FREQ = 3, P_OSCB_FINE = 4, P_OSCB_SYNC = 5,
      P_MIX_A = 6, P_MIX_B = 7, P_MIX_NOISE = 8, P_MIX_SUB = 9,
      P_F_CUTOFF = 10, P_F_RES = 11, P_F_MODE = 12, P_F_ENV = 13, P_F_ENVAMT = 14, P_F_KBTRK = 15, P_F_ATT = 16, P_F_DEC = 17,
      P_F_SUS = 18, P_F_REL = 19, P_F_DELAY = 20, P_F_OUT = 21, P_F_TUNE = 22, P_F_HPF = 23,
      P_A_ATT = 24, P_A_DEC = 25, P_A_SUS = 26, P_A_REL = 27,
      P_LFO_RATE = 28, P_LFO_SHAPE = 29, P_LFO_AMT = 30,
      P_WAH_ON = 31, P_WAH_RATE = 32, P_WAH_DEPTH = 33, P_WAH_MIX = 34, P_WAH_Q = 35,
      P_VIB_ON = 36, P_VIB_RATE = 37, P_VIB_DEPTH = 38,
      P_PORTA_ON = 39, P_PORTA_TIME = 40, P_GLIDE = 41, P_MONO = 42, P_LEGATO = 43, P_DRIVE = 44, P_VOL = 45,
      P_EQ_BASS = 46, P_EQ_MID = 47, P_EQ_TREB = 48,
      P_CH_ON = 49, P_CH_RATE = 50, P_CH_DEPTH = 51, P_CH_MIX = 52,
      P_FX_DTIME = 53, P_FX_DFB = 54, P_FX_DMIX = 55, P_FX_REV = 56, P_FX_PP = 57, P_FX_ON = 58;
  public static final int NP = 59;
  static final int MAXVOICES = 24, TBL = 2048;

  final int sr;
  final float[] P = new float[NP];          // parametros globales vigentes (ultimo que llego)
  private final Voice[] voices = new Voice[MAXVOICES];
  private double lastFreq = 0; private int order = 0;
  private final Random rnd = new Random(12345);

  // buses (mono) y salida
  private final float[] busDry = new float[NAMixer.MAXBLOCK], busD = new float[NAMixer.MAXBLOCK], busR = new float[NAMixer.MAXBLOCK];
  private final float[] outL = new float[NAMixer.MAXBLOCK], outR = new float[NAMixer.MAXBLOCK];
  // maestro: EQ de 3 bandas
  private final NAMixer.Biquad eqB = new NAMixer.Biquad(), eqM = new NAMixer.Biquad(), eqT = new NAMixer.Biquad();
  private float eqBv = 1e9f, eqMv = 1e9f, eqTv = 1e9f;
  // delay global
  private final float[] dl; private int dlIdx = 0; private final int dlMax;
  private final NAMixer.Biquad dHp = new NAMixer.Biquad(); private final float[] fbHist = new float[128]; private int fbIdx = 0;
  private boolean dHpInit = false;
  private final NAConv conv = new NAConv();
  private final HashMap<Integer, NAConv.Ir> irCache = new HashMap<Integer, NAConv.Ir>();
  private volatile NAConv.Ir pendingIr = null; private int irKey = -1;

  public NASynth(int sr) {
    this.sr = sr;
    for (int i = 0; i < MAXVOICES; i++) voices[i] = new Voice(sr);
    dlMax = sr + 8; dl = new float[dlMax];
    P[P_VOL] = 92; P[P_F_TUNE] = 440; P[P_F_OUT] = 88; P[P_F_CUTOFF] = 520; P[P_A_SUS] = 0.92f;
  }

  // ================= tablas de onda =================
  private static final double[] SINT = new double[TBL];
  static { for (int i = 0; i < TBL; i++) SINT[i] = Math.sin(2 * Math.PI * i / TBL); }
  private final HashMap<Long, float[]> tables = new HashMap<Long, float[]>();

  /** shape: 0 sine, 1 square, 2 sawtooth, 3 triangle, 4 pulso personalizado (param = pulse). */
  private float[] table(int shape, int param, int nH) {
    long key = ((long) shape << 40) | ((long) param << 20) | nH;
    float[] t = tables.get(key);
    if (t != null) return t;
    double[] b = new double[nH + 1];
    for (int k = 1; k <= nH; k++) {
      switch (shape) {
        case 0: b[k] = k == 1 ? 1 : 0; break;
        case 1: b[k] = (k & 1) == 1 ? 4.0 / (k * Math.PI) : 0; break;
        case 2: b[k] = ((k & 1) == 1 ? 1 : -1) * 2.0 / (k * Math.PI); break;
        case 3: b[k] = (k & 1) == 1 ? (((k - 1) / 2) % 2 == 0 ? 1 : -1) * 8.0 / (Math.PI * Math.PI * k * k) : 0; break;
        default: b[k] = (2.0 / (k * Math.PI)) * Math.sin(k * Math.PI * (param / 100.0)); break;
      }
    }
    double[] w = new double[TBL];
    for (int i = 0; i < TBL; i++) { double s = 0; for (int k = 1; k <= nH; k++) s += b[k] * SINT[(int) (((long) k * i) & (TBL - 1))]; w[i] = s; }
    // normalizacion: pico = 1 (calculado con todos los armonicos de la serie completa para que no cambie con el tono)
    double pk = fullPeak(shape, param);
    t = new float[TBL + 1];
    for (int i = 0; i < TBL; i++) t[i] = (float) (w[i] / pk);
    t[TBL] = t[0];
    tables.put(key, t);
    return t;
  }

  private final HashMap<Long, Double> peaks = new HashMap<Long, Double>();
  private double fullPeak(int shape, int param) {
    if (shape == 0) return 1.0;
    long key = ((long) shape << 20) | param;
    Double p = peaks.get(key);
    if (p != null) return p;
    int K = (shape == 4) ? 63 : 256;
    double[] b = new double[K + 1];
    for (int k = 1; k <= K; k++) {
      switch (shape) {
        case 1: b[k] = (k & 1) == 1 ? 4.0 / (k * Math.PI) : 0; break;
        case 2: b[k] = ((k & 1) == 1 ? 1 : -1) * 2.0 / (k * Math.PI); break;
        case 3: b[k] = (k & 1) == 1 ? (((k - 1) / 2) % 2 == 0 ? 1 : -1) * 8.0 / (Math.PI * Math.PI * k * k) : 0; break;
        default: b[k] = (2.0 / (k * Math.PI)) * Math.sin(k * Math.PI * (param / 100.0)); break;
      }
    }
    double pk = 1e-9;
    for (int i = 0; i < TBL; i++) { double s = 0; for (int k = 1; k <= K; k++) s += b[k] * SINT[(int) (((long) k * i) & (TBL - 1))]; pk = Math.max(pk, Math.abs(s)); }
    peaks.put(key, pk);
    return pk;
  }

  private float[] tableFor(int shape, int pulse, double f0) {
    int maxH = (shape == 4) ? 63 : 200;
    int nH = (int) Math.floor((sr / 2.0) / Math.max(1.0, f0));
    if (nH > maxH) nH = maxH; if (nH < 1) nH = 1;
    return table(shape, shape == 4 ? pulse : 0, nH);
  }

  // ================= voz =================
  static final class Voice {
    final int sr;
    boolean active, held, released, killing; int midi, ord;
    float[] p = new float[NP];
    float[] tA, tB; boolean hasA, hasB, hasSub, hasNoise;
    double phA, phB, phS, phVib, phLfo, phWah, phCh;
    double t = 0, relT = 0, relV = 0, killT = 0, killV = 0; double glideTime, startFreq, freq;
    double gA, gB, gN, gS, cutoffBase, cutoffTracked;
    double baseF, peakF, susF, relTarget, relF;
    boolean ovActive; double ovVal, ovTarget, ovQ, ovQTarget; boolean ovQActive; double filtFreqNow;
    final NAMixer.Biquad filt = new NAMixer.Biquad(), wah = new NAMixer.Biquad(), hpf = new NAMixer.Biquad();
    final float[] chBuf = new float[4096]; int chIdx = 0;
    int coefTick = 0;
    double lfoAmtHz, wahDepthHz, wahBaseF;
    boolean isSample, sLoop; float[] sl, sr2; int sLen; double sPos, sLs, sLe, padVol = 1; int tag;

    Voice(int sr) { this.sr = sr; }
  }

  // ---- entrada de parametros / notas (se llaman desde el hilo de audio via cola del mezclador) ----
  void setParams(float[] np) {
    float oldCut = P[P_F_CUTOFF], oldRes = P[P_F_RES];
    System.arraycopy(np, 0, P, 0, Math.min(NP, np.length));
    if (P[P_F_CUTOFF] != oldCut || P[P_F_RES] != oldRes) {
      for (int i = 0; i < MAXVOICES; i++) {
        Voice v = voices[i];
        if (!v.active || !v.held) continue;
        if (P[P_F_CUTOFF] != oldCut) { v.ovActive = true; v.ovTarget = P[P_F_CUTOFF]; v.ovVal = v.filtFreqNow > 0 ? v.filtFreqNow : v.p[P_F_CUTOFF]; }
        if (P[P_F_RES] != oldRes) { v.ovQActive = true; v.ovQTarget = P[P_F_RES]; if (!(v.ovQ == v.ovQ)) v.ovQ = v.p[P_F_RES]; }
      }
    }
  }

  void noteOn(int midi, float[] np) {
    setParams(np);
    final float[] s = P;
    double freq = 440.0 * Math.pow(2.0, (midi - 69) / 12.0) * (s[P_F_TUNE] / 440.0);
    boolean hadActive = false;
    for (int i = 0; i < MAXVOICES; i++) if (voices[i].active && voices[i].held) { hadActive = true; break; }
    if (s[P_MONO] > 0.5) {
      for (int i = 0; i < MAXVOICES; i++) {
        Voice v = voices[i];
        if (v.active && v.held && !v.killing) { v.killing = true; v.killT = 0; v.killV = ampValue(v); }
        if (v.active && v.held && s[P_LEGATO] < 0.5) v.held = false;
      }
    }
    double startFreq = freq;
    double glide = s[P_GLIDE];
    if (s[P_PORTA_ON] > 0.5) glide = Math.max(glide, s[P_PORTA_TIME]);
    if (lastFreq > 0 && glide > 0.001 && hadActive && s[P_LEGATO] > 0.5) startFreq = lastFreq;
    if (s[P_LEGATO] < 0.5) lastFreq = freq; else if (hadActive) lastFreq = freq;

    Voice v = null;
    for (int i = 0; i < MAXVOICES; i++) if (!voices[i].active) { v = voices[i]; break; }
    if (v == null) { for (int i = 0; i < MAXVOICES; i++) if (v == null || voices[i].ord < v.ord) v = voices[i]; }
    initVoice(v, midi, freq, startFreq, glide);
  }

  private double lastRate = 0;

  /** Voz de muestra (pad con WEWA): la muestra hace de oscilador y pasa por la misma cadena del sintetizador. */
  void noteOnSample(int tag, int midi, float[][] smp, double rate, boolean loop, double ls, double le, float vol, float[] np) {
    setParams(np);
    final float[] s = P;
    boolean hadActive = false;
    for (int i = 0; i < MAXVOICES; i++) if (voices[i].active && voices[i].held) { hadActive = true; break; }
    if (s[P_MONO] > 0.5) {
      for (int i = 0; i < MAXVOICES; i++) {
        Voice v = voices[i];
        if (v.active && v.held && !v.killing) { v.killing = true; v.killT = 0; v.killV = ampValue(v); }
        if (v.active && v.held) v.held = false;
      }
    }
    double glide = s[P_GLIDE];
    if (s[P_PORTA_ON] > 0.5) glide = Math.max(glide, s[P_PORTA_TIME]);
    double startRate = rate;
    if (lastRate > 0 && glide > 0.001 && hadActive && s[P_LEGATO] > 0.5) startRate = lastRate;
    if (s[P_LEGATO] < 0.5) lastRate = rate; else if (hadActive) lastRate = rate;
    Voice v = null;
    for (int i = 0; i < MAXVOICES; i++) if (!voices[i].active) { v = voices[i]; break; }
    if (v == null) { for (int i = 0; i < MAXVOICES; i++) if (v == null || voices[i].ord < v.ord) v = voices[i]; }
    initVoice(v, midi, rate, startRate, glide);
    v.isSample = true; v.tag = tag; v.padVol = vol;
    v.sl = smp[0]; v.sr2 = smp[1]; v.sLen = v.sl.length; v.sPos = 0;
    v.sLoop = loop; v.sLs = ls * sr; v.sLe = le > 0 ? Math.min(le * sr, v.sLen) : v.sLen;
    if (v.sLoop && v.sLe - v.sLs < 2) v.sLoop = false;
    v.hasA = false; v.hasB = false; v.hasNoise = false; v.hasSub = false;
    v.midi = -1000 - tag;
  }

  void noteOffTag(int tag) {
    for (int i = 0; i < MAXVOICES; i++) {
      Voice v = voices[i];
      if (v.active && v.isSample && v.held && v.tag == tag) {
        v.held = false; v.released = true; v.relT = v.t; v.relV = ampValueNoRel(v);
        if (v.p[P_F_ENV] > 0.5) v.relF = filtValueNoRel(v);
      }
    }
  }
  void fastTag(int tag) {
    for (int i = 0; i < MAXVOICES; i++) {
      Voice v = voices[i];
      if (v.active && v.isSample && v.tag == tag && !v.killing) { v.killing = true; v.killT = 0; v.killV = ampValue(v); v.held = false; }
    }
  }

  private void initVoice(Voice v, int midi, double freq, double startFreq, double glide) {
    final float[] s = P;
    System.arraycopy(s, 0, v.p, 0, NP);
    v.active = true; v.held = true; v.released = false; v.killing = false; v.midi = midi; v.ord = ++order; v.isSample = false; v.padVol = 1;
    v.t = 0; v.phA = 0; v.phB = 0; v.phS = 0; v.phVib = 0; v.phLfo = 0; v.phWah = 0; v.phCh = 0;
    v.glideTime = glide; v.startFreq = startFreq; v.freq = freq;
    v.ovActive = false; v.ovQActive = false; v.ovQ = Double.NaN; v.filtFreqNow = 0; v.coefTick = 0;
    java.util.Arrays.fill(v.chBuf, 0f); v.chIdx = 0;
    v.filt.reset(); v.wah.reset(); v.hpf.reset();
    float out = s[P_F_OUT] / 100f;
    v.gA = s[P_MIX_A] / 100.0 * 0.8 * out; v.hasA = s[P_MIX_A] / 100.0 > 0.01;
    v.gB = s[P_MIX_B] / 100.0 * 0.8 * out; v.hasB = s[P_MIX_B] / 100.0 > 0.01;
    v.gN = s[P_MIX_NOISE] / 100.0 * 0.3 * out; v.hasNoise = s[P_MIX_NOISE] / 100.0 > 0.01;
    v.gS = s[P_MIX_SUB] / 100.0 * 0.9 * out; v.hasSub = s[P_MIX_SUB] / 100.0 > 0.01;
    // tablas segun el tono mas alto que alcanzara la voz
    double fmax = Math.max(freq, startFreq);
    v.tA = tableFor(s[P_OSCA_SHAPE] == 1 ? 4 : (int) s[P_OSCA_SHAPE], (int) s[P_OSCA_PULSE], fmax);
    v.tB = tableFor(s[P_OSCB_SHAPE] == 1 ? 4 : (int) s[P_OSCB_SHAPE], 38, fmax * Math.max(1.0, s[P_OSCB_FREQ] / 440.0));
    // filtro
    double cutoff = s[P_F_CUTOFF];
    double kb = s[P_F_KBTRK] / 100.0;
    if (kb > 0.01) { double off = midi - 60; double tf = 1 + (off / 12) * kb * 0.8; cutoff = Math.max(20, Math.min(12000, cutoff * tf)); }
    v.cutoffTracked = cutoff;
    double amt = s[P_F_ENVAMT] / 100.0;
    v.peakF = Math.min(4000, cutoff + cutoff * amt * 2.5 + 300);
    v.baseF = Math.max(80, cutoff * (1 - amt * 0.7));
    v.susF = v.baseF + (v.peakF - v.baseF) * s[P_F_SUS];
    v.relTarget = Math.max(30, cutoff * 0.2);
    v.lfoAmtHz = s[P_LFO_AMT] / 100.0 * cutoff * 0.8;
    v.wahDepthHz = (s[P_F_CUTOFF] * (s[P_WAH_DEPTH] / 100.0) * 1.5) + 200;
    v.wahBaseF = Math.max(40, s[P_F_CUTOFF]);
    if (s[P_F_HPF] > 0) v.hpf.setFilter(1, sr, hpfHz(s[P_F_HPF]), 0.7);
  }

  static double hpfHz(double v) { return v <= 0 ? 20 : Math.min(8000, 30 * Math.pow(2, (v / 100) * 6)); }

  void noteOff(int midi) {
    for (int i = 0; i < MAXVOICES; i++) {
      Voice v = voices[i];
      if (v.active && v.held && v.midi == midi) {
        v.held = false; v.released = true;
        v.relT = v.t;
        v.relV = ampValueNoRel(v);
        if (v.p[P_F_ENV] > 0.5) v.relF = filtValueNoRel(v);
      }
    }
  }

  void allOff() {
    for (int i = 0; i < MAXVOICES; i++) { Voice v = voices[i]; if (v.active && !v.killing) { v.killing = true; v.killT = 0; v.killV = ampValue(v); v.held = false; } }
  }

  // ---- envolventes ----
  private static double ampValueNoRel(Voice v) {
    double dly = v.p[P_F_DELAY], a = v.p[P_A_ATT], d = v.p[P_A_DEC], su = v.p[P_A_SUS];
    double t = v.t;
    if (t < dly) return 0;
    double u = t - dly;
    if (u < a) return a <= 0 ? 1 : u / a;
    double u2 = u - a;
    if (u2 < d) return d <= 0 ? su : 1 + (su - 1) * u2 / d;
    return su;
  }

  private static double ampValue(Voice v) {
    double base;
    if (v.released) {
      double rd = Math.max(0.18, v.p[P_A_REL]);
      double u = (v.t - v.relT) / rd;
      base = u >= 1 ? 0.0001 : v.relV + (0.0001 - v.relV) * u;
    } else base = ampValueNoRel(v);
    if (v.killing) { double u = v.killT / 0.05; return u >= 1 ? 0 : v.killV * (1 - u); }
    return base;
  }

  private static double filtValueNoRel(Voice v) {
    double dly = v.p[P_F_DELAY], fa = v.p[P_F_ATT], fd = v.p[P_F_DEC];
    double t = v.t;
    if (t < dly) return v.baseF;
    double u = t - dly;
    if (u < fa) return fa <= 0 ? v.peakF : v.baseF + (v.peakF - v.baseF) * u / fa;
    double u2 = u - fa;
    if (u2 < fd) return fd <= 0 ? v.susF : v.peakF + (v.susF - v.peakF) * u2 / fd;
    return v.susF;
  }

  // ================= render =================
  private static double lfoWave(int shape, double ph) { // ph en ciclos [0,1)
    double x = ph - Math.floor(ph);
    switch (shape) {
      case 0: return Math.sin(2 * Math.PI * x);
      case 1: return x < 0.5 ? 1.0 : -1.0;
      case 2: { double y = x + 0.5; y -= Math.floor(y); return 2 * y - 1; }
      default: { // triangulo con fase 0 en 0 subiendo
        if (x < 0.25) return 4 * x; if (x < 0.75) return 2 - 4 * x; return 4 * x - 4; }
    }
  }

  /** Suma el sonido del sintetizador a mixL/mixR. */
  void render(float[] mixL, float[] mixR, int frames) {
    boolean any = false;
    for (int i = 0; i < frames; i++) { busDry[i] = 0; busD[i] = 0; busR[i] = 0; }
    for (int vi = 0; vi < MAXVOICES; vi++) { Voice v = voices[vi]; if (v.active) { renderVoice(v, frames); any = true; } }
    boolean fxOn = P[P_FX_ON] > 0.5;
    boolean revOn = fxOn && P[P_FX_REV] > 0;
    boolean delOn = fxOn && P[P_FX_DMIX] > 0;
    // efectos globales
    for (int i = 0; i < frames; i++) { outL[i] = busDry[i]; outR[i] = busDry[i]; }
    if (delOn || delayRing()) processDelay(frames, delOn);
    if (revOn || conv.hasIr()) processReverb(frames, revOn);
    // maestro: volumen + EQ
    float vol = P[P_VOL] / 100f * 0.9f;
    updateEq();
    boolean eq = P[P_EQ_BASS] != 0 || P[P_EQ_MID] != 0 || P[P_EQ_TREB] != 0;
    for (int i = 0; i < frames; i++) {
      float l = outL[i] * vol, r = outR[i] * vol;
      if (eq) { l = eqT.runL(eqM.runL(eqB.runL(l))); r = eqT.runR(eqM.runR(eqB.runR(r))); }
      mixL[i] += l; mixR[i] += r;
    }
  }

  private boolean delayTail = false;
  private boolean delayRing() { return delayTail; }

  private void updateEq() {
    if (P[P_EQ_BASS] != eqBv) { eqB.set(0, sr, 120, P[P_EQ_BASS], 1); eqBv = P[P_EQ_BASS]; }
    if (P[P_EQ_MID] != eqMv) { eqM.set(1, sr, 1000, P[P_EQ_MID], 0.8); eqMv = P[P_EQ_MID]; }
    if (P[P_EQ_TREB] != eqTv) { eqT.set(2, sr, 4000, P[P_EQ_TREB], 1); eqTv = P[P_EQ_TREB]; }
  }

  private int delayEnergyBlocks = 0;
  private void processDelay(int frames, boolean on) {
    int D = Math.max(129, Math.min(dlMax - 2, (int) Math.round(P[P_FX_DTIME] / 1000.0 * sr)));
    float fb = Math.min(0.6f, P[P_FX_DFB] / 100f), mix = P[P_FX_DMIX] / 100f * 0.65f;
    if (!dHpInit) { dHp.setHighpass(sr, 450, 1.0); dHpInit = true; }
    boolean pp = P[P_FX_PP] > 0.5;
    double gl = 1, gr = 1;
    if (pp) { double x = (0.5 + 1) / 2; gl = Math.cos(x * Math.PI / 2); gr = Math.sin(x * Math.PI / 2); }
    float maxAbs = 0;
    for (int i = 0; i < frames; i++) {
      int rd = dlIdx - D; if (rd < 0) rd += dlMax;
      float y = dl[rd];
      float h = dHp.runL(y);
      float q = fbHist[fbIdx]; fbHist[fbIdx] = h; fbIdx++; if (fbIdx >= 128) fbIdx = 0;
      dl[dlIdx] = (on ? busD[i] : 0f) + fb * q;
      dlIdx++; if (dlIdx >= dlMax) dlIdx = 0;
      float o = y * mix;
      outL[i] += (float) (o * gl); outR[i] += (float) (o * gr);
      float a = Math.abs(y); if (a > maxAbs) maxAbs = a;
    }
    delayTail = maxAbs > 1e-5f || on;
  }

  private void processReverb(int frames, boolean on) {
    float gain = P[P_FX_REV] / 100f * 0.55f;
    NAConv.Ir n = pendingIr;
    if (n != null) { conv.setIr(n); pendingIr = null; }
    if (!conv.hasIr()) return;
    conv.process(on ? busR : ZERO, frames, outL, outR, gain);
  }
  private final float[] ZERO = new float[NAMixer.MAXBLOCK];

  /** Prepara (fuera del hilo de audio) la respuesta al impulso del reverb segun el parametro. */
  public void prepareReverb(float rev) {
    int len = (int) Math.floor(sr * (0.4 + rev / 100.0 * 1.0));
    int key = (int) Math.round(len / 2000.0);
    if (key == irKey) return;
    NAConv.Ir ir;
    synchronized (irCache) {
      ir = irCache.get(key);
      if (ir == null) {
        float[] l = new float[len], r = new float[len];
        Random rr = new Random(777 + key);
        for (int i = 0; i < len; i++) { double e = Math.pow(1 - i / (double) len, 3); l[i] = (float) ((rr.nextDouble() * 2 - 1) * e); r[i] = (float) ((rr.nextDouble() * 2 - 1) * e); }
        float sc = NAConv.webAudioScale(l, r, sr);
        ir = NAConv.prepare(l, r, sc);
        irCache.put(key, ir);
      }
    }
    pendingIr = ir; irKey = key;
  }

  private void renderVoice(Voice v, int frames) {
    final float[] s = v.p;
    final double dt = 1.0 / sr;
    final boolean envOn = s[P_F_ENV] > 0.5;
    final int mode = (int) s[P_F_MODE];
    final boolean wahOn = s[P_WAH_ON] > 0.5, wahMix = s[P_WAH_MIX] < 100;
    final double wMix = s[P_WAH_MIX] / 100.0;
    final boolean vibOn = s[P_VIB_ON] > 0.5 && s[P_VIB_DEPTH] > 0;
    final double vibDepth = s[P_VIB_DEPTH] / 100.0 * 18;
    final boolean lfoOn = s[P_LFO_AMT] > 0;
    final int lfoShape = (int) s[P_LFO_SHAPE];
    final boolean chOn = s[P_CH_ON] > 0.5;
    final double chMixV = s[P_CH_MIX] / 100.0, chDry = 1 - chMixV * 0.5, chWet = chMixV * 0.5, chAmp = s[P_CH_DEPTH] / 100.0 * 0.008;
    final boolean hpfOn = s[P_F_HPF] > 0;
    final double drive = Math.min(100, s[P_DRIVE]);
    final boolean driveOn = s[P_DRIVE] > 0;
    final double dk = drive * 0.6;
    final boolean fxOn = s[P_FX_ON] > 0.5;
    final boolean sendD = fxOn && s[P_FX_DMIX] > 0, sendR = fxOn && s[P_FX_REV] > 0;
    final double oscBmul = s[P_OSCB_FREQ] / 440.0;
    final boolean sync = s[P_OSCB_SYNC] > 0.5 && v.hasA;
    final double qRes = s[P_F_RES];
    final double glide = v.glideTime;
    final double fA0 = v.startFreq, fA1 = v.freq;
    final double ovTauK = 1 - Math.exp(-dt / 0.02);
    final double filtCut = s[P_F_CUTOFF];
    final float[] tA = v.tA, tB = v.tB;

    for (int i = 0; i < frames; i++) {
      double amp = ampValue(v);
      if (v.killing) { v.killT += dt; if (v.killT >= 0.05) { v.active = false; break; } }
      if (v.released && !v.killing && (v.t - v.relT) >= Math.max(0.18, s[P_A_REL]) + 0.0005) { v.active = false; break; }
      // frecuencia base con glisando lineal
      double f = (glide > 0 && v.t < glide) ? fA0 + (fA1 - fA0) * (v.t / glide) : fA1;
      double vib = 0;
      if (vibOn) { vib = Math.sin(2 * Math.PI * v.phVib) * vibDepth; v.phVib += s[P_VIB_RATE] * dt; if (v.phVib > 1e6) v.phVib = 0; }
      double sum = 0, aRaw = 0;
      if (v.isSample) {
        double rate = f; if (vibOn) rate = f * (1 + vib / (261.63 * (s[P_F_TUNE] / 440.0)));
        int i0 = (int) v.sPos; double fr = v.sPos - i0; int i1 = i0 + 1;
        if (v.sLoop && i1 >= (int) v.sLe) i1 = (int) v.sLs + (i1 - (int) v.sLe);
        double xs = 0;
        if (i0 < v.sLen) {
          float a = v.sl[i0], b = i1 < v.sLen ? v.sl[i1] : 0f;
          xs = a + (b - a) * fr;
          if (v.sr2 != v.sl) { float c = v.sr2[i0], d = i1 < v.sLen ? v.sr2[i1] : 0f; xs = (xs + c + (d - c) * fr) * 0.5; }
        }
        v.sPos += rate;
        if (v.sLoop) { if (v.sPos >= v.sLe) v.sPos = v.sLs + (v.sPos - v.sLe); }
        else if (v.sPos >= v.sLen) { v.active = false; break; }
        sum += xs;
      }
      if (v.hasA) {
        double fa = f + vib;
        aRaw = tbl(tA, v.phA);
        v.phA += fa * dt; v.phA -= Math.floor(v.phA);
        sum += aRaw * v.gA;
      }
      if (v.hasNoise) sum += (rnd.nextDouble() * 2 - 1) * v.gN;
      if (v.hasSub) {
        double fs = ((glide > 0 && v.t < glide) ? fA0 + (fA1 - fA0) * (v.t / glide) : fA1) / 2;
        sum += SINT_I(v.phS) * v.gS;
        v.phS += fs * dt; v.phS -= Math.floor(v.phS);
      }
      if (v.hasB) {
        double fb0 = ((glide > 0.01 && v.t < glide) ? fA0 + (fA1 - fA0) * (v.t / glide) : fA1) * oscBmul + s[P_OSCB_FINE];
        double fb = fb0 + (vibOn ? vib * 0.9 : 0) + (sync ? aRaw : 0);
        sum += tbl(tB, v.phB) * v.gB;
        v.phB += fb * dt; v.phB -= Math.floor(v.phB);
      }
      sum *= amp;
      // frecuencia de corte
      if ((v.coefTick++ & 7) == 0) {
        double base;
        if (v.ovActive) {
          v.ovVal += (v.ovTarget - v.ovVal) * Math.min(1.0, ovTauK * 8);
          base = v.ovVal;
        } else if (envOn) {
          if (v.released) {
            double u = v.p[P_F_REL] <= 0 ? 1 : (v.t - v.relT) / v.p[P_F_REL];
            base = u >= 1 ? v.relTarget : v.relF + (v.relTarget - v.relF) * u;
          } else base = filtValueNoRel(v);
        } else base = filtCut;
        v.filtFreqNow = base;
        double fcut = base;
        if (lfoOn) { fcut += lfoWave(lfoShape, v.phLfo) * v.lfoAmtHz; }
        double q = v.ovQActive ? v.ovQ + (v.ovQTarget - v.ovQ) * Math.min(1.0, ovTauK * 8) : qRes;
        if (v.ovQActive) v.ovQ = q;
        v.filt.setFilter(mode, sr, fcut, q);
        if (wahOn) {
          double wf = v.wahBaseF + Math.sin(2 * Math.PI * v.phWah) * v.wahDepthHz;
          v.wah.setFilter(2, sr, wf, s[P_WAH_Q]);
        }
      }
      if (lfoOn) { v.phLfo += s[P_LFO_RATE] * dt; v.phLfo -= Math.floor(v.phLfo); }
      if (wahOn) { v.phWah += s[P_WAH_RATE] * dt; v.phWah -= Math.floor(v.phWah); }
      float y = v.filt.runL((float) sum);
      float voiceOut, sendSig;
      if (wahOn) {
        float w = v.wah.runL(y);
        if (wahMix) { voiceOut = (float) (y * (1 - wMix) + w * wMix); sendSig = y; }
        else { voiceOut = w; sendSig = w; }
      } else { voiceOut = y; sendSig = y; }
      if (v.isSample) { voiceOut *= (float) v.padVol; sendSig *= (float) v.padVol; }
      if (sendD) busD[i] += sendSig;
      if (sendR) busR[i] += sendSig;
      float o = voiceOut;
      if (hpfOn) o = v.hpf.runL(o);
      if (driveOn) o = (float) shape(o, dk);
      if (chOn) {
        v.chBuf[v.chIdx] = o;
        double dsec = 0.02 + Math.sin(2 * Math.PI * v.phCh) * chAmp;
        v.phCh += s[P_CH_RATE] * dt; v.phCh -= Math.floor(v.phCh);
        double rp = v.chIdx - dsec * sr; while (rp < 0) rp += 4096;
        int i0 = (int) rp; double fr = rp - i0; int i1 = (i0 + 1) & 4095; i0 &= 4095;
        float wet = (float) (v.chBuf[i0] + (v.chBuf[i1] - v.chBuf[i0]) * fr);
        v.chIdx = (v.chIdx + 1) & 4095;
        o = (float) (o * chDry + wet * chWet);
      }
      busDry[i] += o;
      v.t += dt;
    }
  }

  private static double SINT_I(double ph) { double x = ph * TBL; int i = (int) x; double fr = x - i; i &= TBL - 1; return SINT[i] + (SINT[(i + 1) & (TBL - 1)] - SINT[i]) * fr; }
  private static double tbl(float[] t, double ph) { double x = ph * TBL; int i = (int) x; double fr = x - i; if (i >= TBL) i = TBL - 1; return t[i] + (t[i + 1] - t[i]) * fr; }

  private static double shape(double x, double k) { // curva de 1024 puntos del sintetizador, interpolada (sin sobremuestreo)
    if (x > 1) x = 1; if (x < -1) x = -1;
    double pos = (x + 1) * 512.0; int i = (int) pos; if (i >= 1023) { i = 1022; pos = 1023; } double fr = pos - i;
    double x0 = i / 512.0 - 1, x1 = (i + 1) / 512.0 - 1;
    double c0 = ((1 + k) * x0) / (1 + k * Math.abs(x0)), c1 = ((1 + k) * x1) / (1 + k * Math.abs(x1));
    return c0 + (c1 - c0) * fr;
  }
}
