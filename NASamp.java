package PACKAGE_PLACEHOLDER;

/** Reproductor de muestras de los PADS (SF2 / WAV): afinacion por velocidad, loop, ADSR, filtro, LFO, reverb y delay. */
public class NASamp {
  static final int MAXV = 20;
  final int sr;
  private final NAMixer mixer;
  private final V[] vs = new V[MAXV];
  private int order = 0;

  static final class V {
    boolean active, srcDone, released, cutNow; int tag, ord;
    float[] l, r; int len; double pos;
    boolean loop; double ls, le;
    double base, t, portaG, vibAmt;
    boolean useF, lfoOn; final NAMixer.Biquad f = new NAMixer.Biquad(); double cut, q, lfoRate, lfoFrac; int tick;
    boolean adsr; double att, dec, sus, vol; double rel, relT, relV, relFull;
    boolean hasRv; float[] rl, rr; int rLen, rI; float[] hl = new float[128], hr = new float[128]; int hI; float rFb, rWet, rDry;
    boolean hasD; float[] dl, dr; int dLen, dI; float[] el = new float[128], er = new float[128]; int eI; float dFb;
    int quiet; double life;
  }

  public NASamp(NAMixer m, int sr) { this.mixer = m; this.sr = sr; for (int i = 0; i < MAXV; i++) vs[i] = new V(); }

  /** p: [0]=rate [1]=porta [2]=vib [3]=cutoff [4]=res [5]=lfoRate [6]=lfoDepth [7]=att [8]=dec [9]=sus [10]=vol [11]=reverb [12]=delayTime(ms) [13]=delayFb [14]=release */
  void noteOn(int tag, float[][] smp, boolean loop, double ls, double le, float[] p) {
    V v = null;
    for (int i = 0; i < MAXV; i++) if (!vs[i].active) { v = vs[i]; break; }
    if (v == null) { for (int i = 0; i < MAXV; i++) if (v == null || vs[i].ord < v.ord) v = vs[i]; }
    v.active = true; v.srcDone = false; v.released = false; v.cutNow = false; v.tag = tag; v.ord = ++order;
    v.l = smp[0]; v.r = smp[1]; v.len = v.l.length; v.pos = 0;
    v.loop = loop; v.ls = ls * sr; v.le = le > 0 ? Math.min(le * sr, v.len) : v.len;
    if (v.loop && v.le - v.ls < 2) v.loop = false;
    v.base = p[0]; v.t = 0; v.portaG = p[1] > 0.01 ? 0.02 + p[1] * 0.3 : 0; v.vibAmt = p[2] > 0.01 ? p[2] * 4 : 0;
    double cutoff = p[3], res = p[4];
    v.useF = cutoff < 19999 || res > 0.01;
    v.cut = Math.min(20000, Math.max(40, cutoff)); v.q = res;
    v.lfoOn = v.useF && p[6] > 0.5; v.lfoRate = Math.max(0.05, p[5]); v.lfoFrac = v.cut * (p[6] / 100.0) * 0.9; v.tick = 0;
    v.f.reset(); if (v.useF) v.f.setFilter(0, sr, v.cut, v.q);
    v.att = p[7]; v.dec = p[8]; v.sus = p[9]; v.vol = p[10];
    v.adsr = p[7] > 0.001 || p[8] > 0.001 || p[9] < 0.999;
    v.rel = p[14];
    double rv = p[11];
    v.hasRv = rv > 0.01;
    if (v.hasRv) {
      v.rLen = Math.max(1, (int) Math.round((0.06 + rv * 0.06) * sr));
      if (v.rl == null || v.rl.length < v.rLen) { v.rl = new float[v.rLen]; v.rr = new float[v.rLen]; } else { java.util.Arrays.fill(v.rl, 0f); java.util.Arrays.fill(v.rr, 0f); }
      v.rI = 0; java.util.Arrays.fill(v.hl, 0f); java.util.Arrays.fill(v.hr, 0f); v.hI = 0;
      v.rDry = (float) (1 - rv * 0.25); v.rWet = (float) (rv * 0.25); v.rFb = (float) (0.1 + rv * 0.15);
    }
    v.hasD = p[12] > 0.5 || p[13] > 0.001;
    if (v.hasD) {
      double dt = p[12] > 0.5 ? p[12] / 1000.0 : 0.25;
      v.dLen = Math.max(1, (int) Math.round(Math.min(1.0, dt) * sr));
      if (v.dl == null || v.dl.length < v.dLen) { v.dl = new float[v.dLen]; v.dr = new float[v.dLen]; } else { java.util.Arrays.fill(v.dl, 0f); java.util.Arrays.fill(v.dr, 0f); }
      v.dI = 0; java.util.Arrays.fill(v.el, 0f); java.util.Arrays.fill(v.er, 0f); v.eI = 0;
      v.dFb = (float) Math.min(0.9, p[13]);
    }
    v.quiet = 0; v.life = 0;
  }

  void noteOff(int tag) {
    for (int i = 0; i < MAXV; i++) {
      V v = vs[i];
      if (v.active && v.tag == tag && !v.released) { release(v); }
    }
  }
  /** Parada rapida (3 ms) de la voz. */
  void stop(int tag) { for (int i = 0; i < MAXV; i++) { V v = vs[i]; if (v.active && v.tag == tag) { v.cutNow = true; v.released = true; v.relT = v.t; v.relV = gain(v); v.rel = -1; } } }
  void stopAll() { for (int i = 0; i < MAXV; i++) { V v = vs[i]; if (v.active) { v.cutNow = true; v.released = true; v.relT = v.t; v.relV = gain(v); v.rel = -1; } } }

  private void release(V v) { v.released = true; v.relT = v.t; v.relV = gainNoRel(v); }

  private static double gainNoRel(V v) {
    double t = v.t;
    if (!v.adsr) return v.vol;
    if (t < v.att) return v.att <= 0 ? v.vol : v.vol * t / v.att;
    double u = t - v.att;
    if (u < v.dec) return v.dec <= 0 ? v.vol * v.sus : v.vol * (1 + (v.sus - 1) * u / v.dec);
    return v.vol * v.sus;
  }
  private static double gain(V v) {
    if (!v.released) return gainNoRel(v);
    return relGain(v);
  }
  private static double relGain(V v) {
    if (v.rel < 0) return 0;
    double u = (v.t - v.relT) / Math.max(1e-4, v.rel);
    if (u >= 1) return v.relV > 0 ? 0.001 : 0;
    if (v.relV <= 0) return 0;
    return v.relV * Math.pow(0.001 / v.relV, u);
  }

  void render(float[] mixL, float[] mixR, int frames) {
    final double dt = 1.0 / sr;
    for (int vi = 0; vi < MAXV; vi++) {
      V v = vs[vi];
      if (!v.active) continue;
      final boolean fx = v.hasRv || v.hasD;
      for (int i = 0; i < frames; i++) {
        double xl = 0, xr = 0;
        if (!v.srcDone) {
          // velocidad de reproduccion
          double rate = v.base;
          if (v.portaG > 0 && v.t < v.portaG) rate = v.base * 0.5 * Math.pow(2.0, v.t / v.portaG);
          if (v.vibAmt > 0) rate += Math.sin(2 * Math.PI * 5.0 * v.t) * v.vibAmt;
          int i0 = (int) v.pos; double fr = v.pos - i0;
          int i1 = i0 + 1;
          if (v.loop && i1 >= (int) v.le) i1 = (int) v.ls + (i1 - (int) v.le);
          if (i0 < v.len) {
            float a = v.l[i0], b = i1 < v.len ? v.l[i1] : 0f;
            xl = a + (b - a) * fr;
            if (v.r == v.l) xr = xl; else { float c = v.r[i0], d = i1 < v.len ? v.r[i1] : 0f; xr = c + (d - c) * fr; }
          }
          v.pos += rate;
          if (v.loop) { if (v.pos >= v.le) v.pos = v.ls + (v.pos - v.le); }
          else if (v.pos >= v.len) v.srcDone = true;
          // filtro
          if (v.useF) {
            if (v.lfoOn && (v.tick++ & 7) == 0) v.f.setFilter(0, sr, v.cut + Math.sin(2 * Math.PI * v.lfoRate * v.t) * v.lfoFrac, v.q);
            xl = v.f.runL((float) xl); xr = v.f.runR((float) xr);
          }
          // ganancia (ADSR / release)
          double g = v.released ? relGain(v) : gainNoRel(v);
          if (v.released && v.cutNow) { double u = (v.t - v.relT) / 0.003; g = u >= 1 ? 0 : v.relV * (1 - u); }
          xl *= g; xr *= g;
          if (v.released) {
            double lim = v.cutNow ? 0.003 : (v.rel < 0 ? 0.01 : v.rel + 0.05);
            if (v.t - v.relT >= lim) v.srcDone = true;
          }
        }
        double ol, or;
        if (v.hasRv) {
          int ri = v.rI;
          float yl = v.rl[ri], yr = v.rr[ri];
          float ql = v.hl[v.hI], qr = v.hr[v.hI]; v.hl[v.hI] = yl; v.hr[v.hI] = yr; v.hI++; if (v.hI >= 128) v.hI = 0;
          v.rl[ri] = (float) (xl + v.rFb * ql); v.rr[ri] = (float) (xr + v.rFb * qr);
          v.rI++; if (v.rI >= v.rLen) v.rI = 0;
          ol = xl * v.rDry + yl * v.rWet; or = xr * v.rDry + yr * v.rWet;
        } else { ol = xl; or = xr; }
        if (v.hasD) {
          int di = v.dI;
          float yl = v.dl[di], yr = v.dr[di];
          float ql = v.el[v.eI] * v.dFb, qr = v.er[v.eI] * v.dFb; v.el[v.eI] = yl; v.er[v.eI] = yr; v.eI++; if (v.eI >= 128) v.eI = 0;
          v.dl[di] = (float) (xl + ql); v.dr[di] = (float) (xr + qr);
          v.dI++; if (v.dI >= v.dLen) v.dI = 0;
          ol += yl * v.dFb; or += yr * v.dFb;
        }
        mixL[i] += (float) ol; mixR[i] += (float) or;
        v.t += dt;
        if (v.srcDone) {
          if (!fx) { v.active = false; break; }
          double a = Math.abs(ol) + Math.abs(or);
          if (a < 1e-6) { if (++v.quiet > 4800) { v.active = false; break; } } else v.quiet = 0;
          if (v.t - v.relT > 10) { v.active = false; break; }
        }
      }
    }
  }
}
