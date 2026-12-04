package PACKAGE_PLACEHOLDER;

/** Convolucion por particiones (FFT) para el reverb. Bloque de 512 muestras: agrega ~10 ms de pre-retardo al reverb. */
public class NAConv {
  public static final int B = 512, N = 1024, H = N / 2 + 1;

  /** Respuesta al impulso ya convertida a espectros (se prepara fuera del hilo de audio). */
  public static final class Ir {
    final int parts; final float[][][] re, im; // [canal][particion][bin]
    Ir(int parts) { this.parts = parts; re = new float[2][parts][H]; im = new float[2][parts][H]; }
  }

  private static final double[] COS = new double[N / 2], SIN = new double[N / 2];
  private static final int[] REV = new int[N];
  static {
    for (int i = 0; i < N / 2; i++) { COS[i] = Math.cos(2 * Math.PI * i / N); SIN[i] = -Math.sin(2 * Math.PI * i / N); }
    int bits = 10;
    for (int i = 0; i < N; i++) { int r = 0; for (int b = 0; b < bits; b++) if ((i & (1 << b)) != 0) r |= 1 << (bits - 1 - b); REV[i] = r; }
  }

  static void fft(double[] re, double[] im, boolean inverse) {
    for (int i = 0; i < N; i++) { int j = REV[i]; if (j > i) { double t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; } }
    for (int len = 2; len <= N; len <<= 1) {
      int half = len >> 1, step = N / len;
      for (int i = 0; i < N; i += len) {
        for (int k = 0; k < half; k++) {
          double wr = COS[k * step], wi = inverse ? -SIN[k * step] : SIN[k * step];
          int a = i + k, b = a + half;
          double xr = re[b] * wr - im[b] * wi, xi = re[b] * wi + im[b] * wr;
          re[b] = re[a] - xr; im[b] = im[a] - xi; re[a] += xr; im[a] += xi;
        }
      }
    }
    if (inverse) { for (int i = 0; i < N; i++) { re[i] /= N; im[i] /= N; } }
  }

  /** Normalizacion igual a la de ConvolverNode de Web Audio. */
  public static float webAudioScale(float[] l, float[] r, int sr) {
    double sum = 0; int n = l.length;
    for (int i = 0; i < n; i++) sum += (double) l[i] * l[i] + (double) r[i] * r[i];
    double power = Math.sqrt(sum / (2.0 * n));
    if (Double.isNaN(power) || Double.isInfinite(power) || power < 0.000125) power = 0.000125;
    double scale = 1.0 / power;
    scale *= 0.00125;
    scale *= 44100.0 / sr;
    return (float) scale;
  }

  public static Ir prepare(float[] l, float[] r, float scale) {
    int len = l.length;
    int parts = Math.max(1, (len + B - 1) / B);
    Ir ir = new Ir(parts);
    double[] re = new double[N], im = new double[N];
    for (int ch = 0; ch < 2; ch++) {
      float[] src = ch == 0 ? l : r;
      for (int p = 0; p < parts; p++) {
        for (int i = 0; i < N; i++) { re[i] = 0; im[i] = 0; }
        for (int i = 0; i < B; i++) { int idx = p * B + i; if (idx < len) re[i] = src[idx] * scale; }
        fft(re, im, false);
        for (int k = 0; k < H; k++) { ir.re[ch][p][k] = (float) re[k]; ir.im[ch][p][k] = (float) im[k]; }
      }
    }
    return ir;
  }

  // ---- estado de ejecucion (hilo de audio) ----
  private Ir ir;
  private float[][] fdlRe, fdlIm; private int fdlPos = 0;
  private final float[] prev = new float[B], cur = new float[B];
  private int curN = 0;
  private final float[] outL = new float[B], outR = new float[B];
  private int outPos = B; // al inicio no hay salida pendiente: devuelve silencio hasta completar el primer bloque
  private boolean outValid = false;
  private final double[] re = new double[N], im = new double[N];
  private final double[] accRe = new double[H], accIm = new double[H];

  public void setIr(Ir n) {
    ir = n;
    if (n == null) return;
    if (fdlRe == null || fdlRe.length != n.parts) { fdlRe = new float[n.parts][H]; fdlIm = new float[n.parts][H]; fdlPos = 0; }
  }

  public boolean hasIr() { return ir != null; }

  /** Procesa n muestras de entrada y suma el resultado en dstL/dstR. */
  public void process(float[] in, int n, float[] dstL, float[] dstR, float gain) {
    if (ir == null) return;
    for (int i = 0; i < n; i++) {
      cur[curN++] = in[i];
      if (curN == B) { block(); curN = 0; outPos = 0; outValid = true; }
      if (outValid && outPos < B) { dstL[i] += outL[outPos] * gain; dstR[i] += outR[outPos] * gain; outPos++; }
    }
  }

  private void block() {
    final Ir r = ir;
    for (int i = 0; i < B; i++) { re[i] = prev[i]; im[i] = 0; re[B + i] = cur[i]; im[B + i] = 0; }
    fft(re, im, false);
    final int P = r.parts;
    fdlPos = (fdlPos + P - 1) % P;
    for (int k = 0; k < H; k++) { fdlRe[fdlPos][k] = (float) re[k]; fdlIm[fdlPos][k] = (float) im[k]; }
    for (int ch = 0; ch < 2; ch++) {
      for (int k = 0; k < H; k++) { accRe[k] = 0; accIm[k] = 0; }
      for (int p = 0; p < P; p++) {
        int idx = fdlPos + p; if (idx >= P) idx -= P;
        float[] xr = fdlRe[idx], xi = fdlIm[idx], hr = r.re[ch][p], hi = r.im[ch][p];
        for (int k = 0; k < H; k++) {
          accRe[k] += (double) xr[k] * hr[k] - (double) xi[k] * hi[k];
          accIm[k] += (double) xr[k] * hi[k] + (double) xi[k] * hr[k];
        }
      }
      for (int k = 0; k < H; k++) { re[k] = accRe[k]; im[k] = accIm[k]; }
      for (int k = 1; k < N / 2; k++) { re[N - k] = accRe[k]; im[N - k] = -accIm[k]; }
      fft(re, im, true);
      float[] o = ch == 0 ? outL : outR;
      for (int i = 0; i < B; i++) o[i] = (float) re[B + i];
    }
    System.arraycopy(cur, 0, prev, 0, B);
  }
}
