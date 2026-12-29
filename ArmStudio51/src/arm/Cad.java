package arm;

import static java.lang.Math.*;

import java.awt.image.*;
import java.io.*;
import java.util.Arrays;

/**
 * STEP-derived indexed meshes, orthographic projection and depth buffer. All points and pivot
 * coordinates are in the assembly's millimetre frame.
 */
final class Cad {
  record Part(int group, int shade, float[] vertices, int[] faces) {}

  final Part[] parts;

  Cad() throws IOException {
    try (DataInputStream in =
        new DataInputStream(new BufferedInputStream(new FileInputStream("assembly.mesh")))) {
      parts = new Part[in.readInt()];
      for (int i = 0; i < parts.length; i++) {
        int g = in.readInt(), shade = in.readInt();
        float[] p = new float[in.readInt() * 3];
        int[] f = new int[in.readInt() * 3];
        for (int j = 0; j < p.length; j++) p[j] = in.readFloat();
        for (int j = 0; j < f.length; j++) f[j] = in.readInt() * 3;
        parts[i] = new Part(g, shade, p, f);
      }
    }
  }

  static final int W = 1500, H = 1024;
  final float[] depth = new float[W * H];
  final int[] colors = new int[W * H];
  final float[] tmp = new float[300000];

  record View(double az, double elevation, double zoom, double dx, double dy, int[] counts) {}

  BufferedImage render(View v) {
    Arrays.fill(depth, -Float.MAX_VALUE);
    Arrays.fill(colors, 0);
    double ca = cos(v.az), sa = sin(v.az), ce = cos(v.elevation), se = sin(v.elevation);
    double t = toRadians(Motion.units(0, v.counts[0])), ct = cos(t), st = sin(t);
    double a = -toRadians(Motion.units(1, v.counts[1])), c1 = cos(a), s1 = sin(a);
    double b = -toRadians(Motion.units(2, v.counts[2])), c2 = cos(b), s2 = sin(b);
    double grip = Motion.units(3, v.counts[3]), cg = cos(grip / 4.8), sg = sin(grip / 4.8);
    double scale = 2.18 * v.zoom;
    for (Part part : parts) {
      float[] p = part.vertices;
      int g = part.group;
      for (int j = 0; j < p.length; j += 3) {
        double x = p[j], y = p[j + 1], z = p[j + 2];
        if (g == 4) x -= grip;
        if (g == 5) x += grip;
        if (g == 6) {
          double u = x - 11.25, w = y + 192.09;
          x = 11.25 + cg * u - sg * w;
          y = -192.09 + sg * u + cg * w;
        }
        if (g >= 3) {
          double u = y - 68.54, w = z - 287.09;
          y = 68.54 + c2 * u - s2 * w;
          z = 287.09 + s2 * u + c2 * w;
        }
        if (g >= 2) {
          double u = y, w = z - 124.98;
          y = c1 * u - s1 * w;
          z = 124.98 + s1 * u + c1 * w;
        }
        if (g >= 1) {
          double u = x;
          x = ct * u - st * y;
          y = st * u + ct * y;
        }
        x -= 20;
        y += 86;
        z -= 162;
        double front = -ca * x - sa * y;
        tmp[j] = (float) (W * .5 + v.dx + (sa * x - ca * y) * scale);
        tmp[j + 1] = (float) (H * .5 + v.dy - (ce * z - se * front) * scale);
        tmp[j + 2] = (float) ((ce * front + se * z) * scale);
      }
      int[] f = part.faces;
      for (int j = 0; j < f.length; j += 3) triangle(f[j], f[j + 1], f[j + 2], part.shade);
    }
    BufferedImage image = new BufferedImage(W, H, BufferedImage.TYPE_INT_ARGB);
    int[] dest = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
    for (int i = 0; i < dest.length; i++)
      if (colors[i] > 0) {
        int color = colors[i];
        if (i > W && i < dest.length - W) {
          float z = depth[i];
          if (z - depth[i - 1] > 9
              || z - depth[i + 1] > 9
              || z - depth[i - W] > 9
              || z - depth[i + W] > 9) color = (int) (color * .52);
          else if (depth[i - 1] - z > 8 || depth[i - W] - z > 8) color = (int) (color * .66);
        }
        dest[i] = 0xff000000 | color * 0x10101;
      }
    return image;
  }

  void triangle(int a, int b, int c, int shade) {
    float x = tmp[a], y = tmp[a + 1], z = tmp[a + 2];
    float dx = tmp[b] - x, dy = tmp[b + 1] - y, dz = tmp[b + 2] - z;
    float ex = tmp[c] - x, ey = tmp[c + 1] - y, ez = tmp[c + 2] - z;
    float det = dx * ey - dy * ex;
    if (abs(det) < .005f) return;
    int x0 = max(0, (int) ceil(min(x, min(tmp[b], tmp[c])))),
        x1 = min(W - 1, (int) max(x, max(tmp[b], tmp[c])));
    int y0 = max(0, (int) ceil(min(y, min(tmp[b + 1], tmp[c + 1])))),
        y1 = min(H - 1, (int) max(y, max(tmp[b + 1], tmp[c + 1])));
    if (x0 > x1 || y0 > y1) return;
    float nx = (dy * ez - dz * ey) / det, ny = (dz * ex - dx * ez) / det;
    double k = 1 / sqrt(nx * nx + ny * ny + 1), light = max(0, (-.38 * nx - .74 * ny + .56) * k);
    int color =
        (int)
            min(
                255,
                shade * (.33 + .67 * light)
                    + 32 * pow(1 - k, 3)
                    + 42 * pow(max(0, (-.22 * nx - .4 * ny + .89) * k), 30));
    float inv = 1 / det;
    for (int r = y0; r <= y1; r++) {
      float v = r - y;
      for (int q = x0; q <= x1; q++) {
        float u = q - x, h = (u * ey - v * ex) * inv, l = (v * dx - u * dy) * inv;
        if (h < -.00002f || l < -.00002f || h + l > 1.00002f) continue;
        int idx = r * W + q;
        float d = z + h * dz + l * ez;
        if (d > depth[idx]) {
          depth[idx] = d;
          colors[idx] = color;
        }
      }
    }
  }
}
