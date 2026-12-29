package arm;

import com.sun.jna.*;
import com.sun.jna.win32.StdCallLibrary;
import java.util.*;

/** Hardware-independent motion math. Position is in commanded microsteps. */
final class Motion {
  static final String AX = "XYZE";
  static final String[] NAMES = {"Turret", "Link 1", "Link 2", "Gripper"};
  static final double[] GAIN = {40, 10, 14.4, Math.PI * 9.6}, CAP = {300, 300, 300, 40};
  static final int STEPS = 3200;
  static final double DT = .06;

  static double units(int i, int count) {
    return GAIN[i] * count / STEPS;
  }

  static int toSteps(int i, double x) {
    return (int) Math.round(x * STEPS / GAIN[i]);
  }

  static String fmt(String s, Object... args) {
    return String.format(Locale.ROOT, s, args);
  }

  static void require(boolean b, String reason) {
    if (!b) throw new IllegalStateException(reason);
  }

  static final class Config {
    boolean[] on = new boolean[4], flip = new boolean[4];
    double[] lo = new double[4], hi = new double[4];
    boolean robot, rack;
    String port = "COM4";
    int baud = 115200, slot;
    double dead = .18, trigger = .10;
    volatile double homeRPM = 55;

    static Config demo() {
      Config c = new Config();
      Arrays.fill(c.on, true);
      c.lo = new double[] {-90, -45, -65, -6};
      c.hi = new double[] {90, 45, 65, 6};
      return c;
    }

    void validate() {
      require(
          port.matches("COM[1-9][0-9]{0,2}") && (baud == 115200 || baud == 250000),
          "Check COM port and baud");
      require(
          slot >= 0 && slot < 4 && dead >= .05 && dead <= .5 && trigger >= .02 && trigger <= .5,
          "Check controller settings");
      boolean any = false;
      for (int i = 0; i < 4; i++)
        if (on[i]) {
          any = true;
          int max = i == 3 ? 100 : 360;
          require(
              lo[i] >= -max && lo[i] <= 0 && hi[i] >= 0 && hi[i] <= max && lo[i] < hi[i],
              "Measure travel for " + NAMES[i]);
        }
      require(any, "Enable a motor first");
      require(!on[3] || rack, "Confirm dedicated heaterless EM rack mode");
    }
  }

  record Pad(boolean online, boolean a, boolean b, boolean y, boolean neutral, double[] axes) {
    static Pad off() {
      return new Pad(false, false, false, false, true, new double[4]);
    }

    static double norm(double x, double dz) {
      return Math.copySign(Math.max(0, Math.min(1, (Math.abs(x) - dz) / (1 - dz))), x);
    }

    static Pad decode(int buttons, double ly, double ry, double lt, double rt, Config c) {
      boolean left = (buttons & 256) != 0, right = (buttons & 512) != 0;
      double l = norm(lt, c.trigger), r = norm(rt, c.trigger);
      double[] v = {
        (right ? 1 : 0) - (left ? 1 : 0), norm(ly, c.dead), norm(ry, c.dead), l * r > 0 ? 0 : r - l
      };
      return new Pad(
          true,
          (buttons & 4096) != 0,
          (buttons & 8192) != 0,
          (buttons & 0x8000) != 0,
          !left && !right && v[1] == 0 && v[2] == 0 && l == 0 && r == 0,
          v);
    }
  }

  interface Input {
    Pad read(Config c);
  }

  public interface XInput extends StdCallLibrary {
    int XInputGetState(int index, Pointer state);
  }

  static final class Xbox implements Input {
    XInput dll;
    final ThreadLocal<Memory> buf = ThreadLocal.withInitial(() -> new Memory(16));

    Xbox() {
      if (Platform.isWindows())
        for (String lib : new String[] {"xinput1_4", "xinput9_1_0"}) {
          try {
            dll = Native.load(lib, XInput.class);
            break;
          } catch (UnsatisfiedLinkError ignored) {
          }
        }
    }

    public Pad read(Config c) {
      if (dll == null) return Pad.off();
      Memory m = buf.get();
      if (dll.XInputGetState(c.slot, m) != 0) return Pad.off();
      return Pad.decode(
          m.getShort(4) & 65535,
          m.getShort(10) / 32767.,
          m.getShort(14) / 32767.,
          (m.getByte(6) & 255) / 255.,
          (m.getByte(7) & 255) / 255.,
          c);
    }
  }

  static final class Gate {
    boolean ready, armed;
    String reason = "Release A";

    void reset() {
      ready = armed = false;
      reason = "Release A";
    }

    void update(Pad p, boolean focus) {
      if (!focus || !p.online() || p.b()) {
        reset();
        reason = !p.online() ? "Xbox offline" : p.b() ? "Stopped" : "Locked";
        return;
      }
      if (!p.a()) {
        armed = false;
        ready = p.neutral();
        reason = ready ? "Hold A" : "Center controls";
      } else if (!armed) {
        armed = ready && p.neutral();
        ready = false;
        reason = armed ? "A held" : "Release A";
      }
    }
  }

  record Target(int axis, int end, boolean returning) {
    boolean all() {
      return axis == -1;
    }

    boolean done(Plan plan) {
      return all() ? plan.initial() : plan.pos[axis] == end;
    }

    String name() {
      return all() ? "All enabled motors" : NAMES[axis];
    }
  }

  static final class Plan {
    final Config c;
    final int[] min = new int[4], max = new int[4];
    final double[] residual = new double[4], last = new double[4];
    volatile int[] pos = new int[4];

    Plan(Config cfg) {
      c = cfg;
      for (int i = 0; i < 4; i++) {
        min[i] = (int) Math.ceil(c.lo[i] * STEPS / GAIN[i] - 1e-9);
        max[i] = (int) Math.floor(c.hi[i] * STEPS / GAIN[i] + 1e-9);
      }
    }

    Target target(int i, double distance, boolean returning) {
      require(c.on[i], "Channel disabled");
      int n = returning ? 0 : pos[i] + toSteps(i, distance);
      require(n >= min[i] && n <= max[i], "Outside allowed travel");
      require(n != pos[i], returning ? "Already at start" : "Below one microstep");
      return new Target(i, n, returning);
    }

    void clear() {
      Arrays.fill(last, 0);
      Arrays.fill(residual, 0);
    }

    int[] next(Pad p, double[] rpm, Target t) {
      int[] d = new int[4];
      if (!p.online() || !p.a() || p.b() || (t != null && !p.neutral())) {
        clear();
        return d;
      }
      for (int i = 0; i < 4; i++) {
        if (!c.on[i] || (t != null && !t.all() && i != t.axis())) continue;
        require(rpm[i] > 0 && rpm[i] <= CAP[i], "Invalid RPM");
        double v =
            t == null
                ? p.axes()[i] * rpm[i]
                : Math.signum(t.end() - pos[i])
                    * Math.min(rpm[i], t.returning() ? (i == 3 ? 3 : 60) : CAP[i]);
        if (last[i] * v <= 0) residual[i] = 0;
        last[i] = v;
        double exact = v * DT * STEPS / 60 + residual[i];
        int steps = (int) Math.round(exact);
        residual[i] = exact - steps;
        if (t != null && Math.abs(steps) > Math.abs(t.end() - pos[i])) steps = t.end() - pos[i];
        d[i] = Math.max(min[i] - pos[i], Math.min(max[i] - pos[i], steps));
      }
      return d;
    }

    void commit(int[] d) {
      int[] n = pos.clone();
      for (int i = 0; i < 4; i++) {
        n[i] += d[i];
        require(n[i] >= min[i] && n[i] <= max[i], "Travel exceeded");
      }
      pos = n;
    }

    boolean initial() {
      for (int a : pos) if (a != 0) return false;
      return true;
    }
  }

  static boolean any(int[] d) {
    for (int x : d) if (x != 0) return true;
    return false;
  }
}
