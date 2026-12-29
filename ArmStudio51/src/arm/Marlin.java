package arm;

import static arm.Motion.*;

import com.fazecast.jSerialComm.SerialPort;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.*;
import java.util.regex.*;

/** Single owner of the USB connection. No EEPROM writes or automatic homing. */
final class Marlin {
  interface Wire {
    String ask(String line);

    void urgent(String line);

    void close();
  }

  static final class USB implements Wire {
    final SerialPort port;
    final BooleanSupplier halt;
    final byte[] bytes = new byte[512];

    USB(Config c, BooleanSupplier halt) {
      this.halt = halt;
      port = SerialPort.getCommPort(c.port);
      port.setComPortParameters(c.baud, 8, SerialPort.ONE_STOP_BIT, SerialPort.NO_PARITY);
      port.setFlowControl(SerialPort.FLOW_CONTROL_DISABLED);
      port.setComPortTimeouts(SerialPort.TIMEOUT_NONBLOCKING, 0, 0);
      require(port.openPort(), "Cannot open " + c.port);
      try {
        Thread.sleep(3000);
        port.flushIOBuffers();
      } catch (Exception e) {
        close();
        throw new IllegalStateException("USB startup interrupted");
      }
    }

    public void urgent(String line) {
      byte[] b = (line + "\n").getBytes(StandardCharsets.US_ASCII);
      require(port.writeBytes(b, b.length) == b.length, "Incomplete USB write");
    }

    public String ask(String line) {
      require(!halt.getAsBoolean(), "Quick stop");
      urgent(line);
      long end = System.nanoTime() + (line.equals("M400") ? 8L : 4L) * 1_000_000_000L;
      StringBuilder reply = new StringBuilder(), row = new StringBuilder();
      while (System.nanoTime() < end) {
        require(!halt.getAsBoolean(), "Quick stop");
        int n = port.readBytes(bytes, bytes.length);
        require(n >= 0, "USB disconnected");
        if (n == 0) {
          java.util.concurrent.locks.LockSupport.parkNanos(2_000_000);
          continue;
        }
        for (int i = 0; i < n; i++) {
          int b = bytes[i] & 255;
          if (b == '\r') continue;
          if (b != '\n') {
            row.append((char) b);
            require(row.length() < 4096, "Long USB line");
            continue;
          }
          String s = row.toString().trim();
          row.setLength(0);
          require(
              !s.matches(
                  "(?i).*(error:|resend:|unknown command|halted|home .*first|^start$|cold"
                      + " extrusion|too long extrusion|kill called|printer stopped).*"),
              s);
          if (s.matches("(?i)ok(?:\\s.*)?")) {
            require(
                i == n - 1
                    || new String(bytes, i + 1, n - i - 1, StandardCharsets.US_ASCII).isBlank(),
                "Unexpected USB data after OK");
            return reply.toString();
          }
          reply.append(s).append('\n');
          require(reply.length() < 64000, "Oversized USB report");
        }
      }
      throw new IllegalStateException("No acknowledgement for " + line.split(" ")[0]);
    }

    public void close() {
      port.closePort();
    }
  }

  final Config c;
  final Plan plan;
  final Wire wire;
  final Consumer<String> log;
  final double[] cap = new double[4], origin = new double[4];
  static final double[] STOCK = {80, 80, 400, 93}, ARM = {80, 320, 222.22, 8.89};
  double[] steps;
  double zBase, zRPM;
  boolean zChanged, robotChanged, coldChanged, holding, busy;

  // Marlin acknowledges enqueuing, not physical completion. A two-entry window
  // uses stepper Count (never the projected X/Y/Z) to retire one entry at a time.
  record Mark(long[] until, int[] vector) {}

  final Deque<Mark> pending = new ArrayDeque<>();
  long[] endpoint;
  boolean warned;
  long lastSend, worstGap;
  int segments, fences;
  static final Pattern COUNTS =
      Pattern.compile("\\bCount\\s+X:\\s*(-?\\d+)\\s+Y:\\s*(-?\\d+)\\s+Z:\\s*(-?\\d+)(?=\\s|$)");

  static long[] counters(String report) {
    Matcher m = COUNTS.matcher(report);
    if (!m.find()) return null;
    return new long[] {
      Long.parseLong(m.group(1)), Long.parseLong(m.group(2)), Long.parseLong(m.group(3))
    };
  }

  boolean streaming() {
    return busy && endpoint != null && !pending.isEmpty() && tracked(pending.getLast().vector);
  }

  static boolean tracked(int[] d) {
    return d[0] != 0 || d[1] != 0 || d[2] != 0;
  }

  void sent(int[] d) {
    if (endpoint != null) for (int i = 0; i < 3; i++) endpoint[i] += c.flip[i] ? -d[i] : d[i];
    pending.addLast(new Mark(endpoint == null ? null : endpoint.clone(), d.clone()));
  }

  boolean crossed(Mark mark, long[] live) {
    // Small blocks may be merged by Marlin, and step rounding can differ by one.
    for (int i = 0; i < 3; i++) {
      int direction = Integer.signum(mark.vector[i]) * (c.flip[i] ? -1 : 1);
      if (direction * (mark.until[i] - live[i]) > 5) return false;
    }
    return true;
  }

  boolean admit(int[] d, BooleanSupplier valid) {
    boolean reversal = false;
    for (Mark mark : pending)
      for (int i = 0; i < 4; i++) if ((long) d[i] * mark.vector[i] < 0) reversal = true;
    if (!reversal && pending.size() < 2) return true;
    Mark oldest = pending.getFirst();
    if (!reversal && oldest.until != null && tracked(oldest.vector)) {
      long deadline = System.nanoTime() + 400_000_000L;
      while (System.nanoTime() < deadline) {
        if (!valid.getAsBoolean()) return false;
        long[] live = counters(wire.ask("M114"));
        if (live == null) break;
        if (crossed(oldest, live)) {
          pending.removeFirst();
          return true;
        }
        java.util.concurrent.locks.LockSupport.parkNanos(8_000_000L);
      }
    }
    // E-only segments have no XYZ witness. Retain the original bounded fallback.
    if (!reversal && !warned && tracked(oldest.vector)) {
      log.accept("Step counter unavailable or lagging. Using bounded fallback.");
      warned = true;
    }
    fences++;
    wire.ask("M400");
    pending.clear();
    verify();
    return valid.getAsBoolean();
  }

  Marlin(Plan p, Wire w, Consumer<String> logger) {
    plan = p;
    c = p.c;
    wire = w;
    log = logger;
  }

  static double[] fields(String row) {
    double[] out = new double[4];
    Arrays.fill(out, Double.NaN);
    Matcher m = Pattern.compile("([XYZE]):?\\s*([+-]?\\d+(?:\\.\\d+)?)").matcher(row);
    int end = 0;
    while (m.find()) {
      require(row.substring(end, m.start()).isBlank(), "Unexpected field in " + row);
      int i = AX.indexOf(m.group(1));
      double n = Double.parseDouble(m.group(2));
      require(Double.isNaN(out[i]) && Double.isFinite(n), "Invalid or repeated axis");
      out[i] = n;
      end = m.end();
    }
    require(row.substring(end).isBlank(), "Unreadable Marlin line " + row);
    return out;
  }

  static double[] setting(String report, String code) {
    StringBuilder all = new StringBuilder();
    for (String line : report.split("\n")) {
      String row = line.split(";", 2)[0].replaceFirst("^\\s*echo:\\s*", "").trim();
      if (row.matches(code + "(?=[\\sXYZE]).*"))
        all.append(" ").append(row.substring(code.length()));
    }
    return fields(all.toString());
  }

  static double[] position(String reply) {
    for (String s : reply.split("\n")) {
      s = s.replaceFirst("^\\s*echo:\\s*", "").trim();
      if (s.startsWith("X:")) return fields(s.split("Count", 2)[0]);
    }
    throw new IllegalStateException("Missing M114 position");
  }

  static boolean protectedLimits(String report) {
    return Pattern.compile(
            "(?im)^\\s*(?:echo:\\s*)?(M211\\s+S1\\s*;\\s*ON|soft(?:ware)? endstops:\\s*on)\\s*$")
        .matcher(report)
        .find();
  }

  void checkCold(boolean expect) {
    String r = wire.ask("M302").toLowerCase(Locale.ROOT);
    require(
        r.contains("cold extrudes are " + (expect ? "enabled" : "disabled")),
        "Check EM protection. Leave EM off.");
  }

  void drivers() {
    String r = wire.ask("M122").replaceAll("(?m)^echo:\\h*", "");
    Matcher m =
        Pattern.compile("(?im)^\\h*msteps\\h+(\\d+)\\h+(\\d+)\\h+(\\d+)\\h+(\\d+)\\h*$").matcher(r);
    require(
        m.find()
            && Pattern.compile("(?m)^\\h*X\\h+Y\\h+Z\\h+E0?\\h*$")
                .matcher(r.substring(0, m.start()))
                .find(),
        "M122 missing driver table");
    for (int i = 0; i < 4; i++)
      if (c.on[i]) {
        String a = i == 3 ? "E0?" : AX.substring(i, i + 1);
        require(
            m.group(i + 1).equals("16")
                && Pattern.compile("(?im)^\\h*Testing\\h+" + a + "\\h+connection\\.*\\h+OK\\h*$")
                    .matcher(r)
                    .find(),
            "Check " + NAMES[i] + " driver and 16 microsteps");
      }
    require(!m.find(), "Conflicting driver report");
  }

  void inspect() {
    c.validate();
    String info = wire.ask("M115");
    require(
        info.contains("FIRMWARE_NAME:Marlin")
            && info.contains("MACHINE_TYPE:Ender-3")
            && info.contains("Cap:EMERGENCY_PARSER:1"),
        "Expected Ender-3 Marlin with emergency parser");
    wire.ask("G21");
    String cfg = wire.ask("M503");
    double[] cal = setting(cfg, "M92"), limits = setting(cfg, "M203");
    log.accept("M92 " + Arrays.toString(cal));
    log.accept("M203 " + Arrays.toString(limits));
    require(Arrays.equals(cal, ARM) || Arrays.equals(cal, STOCK), "Unrecognized M92 profile");
    steps = cal;
    for (int i = 0; i < 4; i++)
      if (c.on[i]) {
        require(limits[i] > 0, "Invalid M203 " + AX.charAt(i));
        cap[i] = Math.min(CAP[i], limits[i] * steps[i] * 60 / STEPS);
      }
    zBase = limits[2];
    zRPM = cap[2];
    if (c.on[2] && zBase == 5) cap[2] = 300;
    drivers();
    String bounds = wire.ask("M211");
    require(protectedLimits(bounds), "Printer limits not confirmed ON");
    wire.ask("M400");
    double[] here = position(wire.ask("M114"));
    Matcher range =
        Pattern.compile("Min:\\s*(.*?)\\s*Max:\\s*([^\\n]+)", Pattern.DOTALL).matcher(bounds);
    boolean found = range.find();
    double[] low = found ? fields(range.group(1)) : null,
        high = found ? fields(range.group(2)) : null;
    for (int i = 0; i < 4; i++)
      if (c.on[i]) {
        origin[i] = here[i];
        require(Double.isFinite(here[i]), "Missing M114 " + AX.charAt(i));
        if (!c.robot && i < 3) {
          require(
              found && low[i] <= here[i] && here[i] <= high[i],
              "Verify printer limits and starting pose");
          double scale = steps[i] * (c.flip[i] ? -1 : 1);
          double a = (low[i] - here[i]) * scale, b = (high[i] - here[i]) * scale;
          plan.min[i] = Math.max(plan.min[i], (int) Math.ceil(Math.min(a, b)));
          plan.max[i] = Math.min(plan.max[i], (int) Math.floor(Math.max(a, b)));
        }
        log.accept(
            fmt("%s   %.2f to %.2f", NAMES[i], units(i, plan.min[i]), units(i, plan.max[i])));
      }
    if (c.on[3]) {
      require(
          Pattern.compile("(?m)\\bM200\\b[^\\n]*\\b(?:S0|D0)(?:\\.0+)?\\b").matcher(cfg).find(),
          "EM needs non-volumetric units");
      checkCold(false);
    }
    log.accept("Verified Marlin  /  session zero recorded");
  }

  void setZ(double value) {
    wire.ask(fmt("M203 Z%.2f", value));
    String report = wire.ask("M503");
    require(
        setting(report, "M203")[2] == value && Arrays.equals(setting(report, "M92"), steps),
        "Z change unverified");
    log.accept(fmt("Verified M203 Z%.2f", value));
  }

  void verify() {
    String report = wire.ask("M114");
    endpoint = counters(report);
    double[] now = position(report);
    for (int i = 0; i < 4; i++)
      if (c.on[i]) {
        double expected = origin[i] + plan.pos[i] * (c.flip[i] ? -1 : 1) / steps[i];
        require(Math.abs(now[i] - expected) <= .035, "Coordinate mismatch on " + NAMES[i]);
      }
  }

  String gline(int[] d) {
    StringBuilder s = new StringBuilder("G1");
    double dist = 0;
    for (int i = 0; i < 4; i++)
      if (d[i] != 0) {
        require(c.on[i], "Disabled axis");
        double delta = d[i] * (c.flip[i] ? -1 : 1) / steps[i];
        s.append(fmt(" %c%.7f", AX.charAt(i), delta));
        if (i < 3 || dist == 0) dist = Math.hypot(dist, delta);
      }
    return s + fmt(" F%.6f", 60 * dist / DT);
  }

  // Validate live input again after each group of potentially blocking USB checks.
  boolean move(int[] d, double[] rpm, BooleanSupplier valid) {
    if (!any(d) || !valid.getAsBoolean()) return false;
    if (!busy) {
      busy = true;
      lastSend = worstGap = 0;
      segments = fences = 0;
      warned = false;
      verify();
      if (!valid.getAsBoolean()) return false;
      if (!holding) {
        String enable = "M17";
        for (int i = 0; i < 4; i++) if (c.on[i]) enable += " " + AX.charAt(i);
        wire.ask("M84 S0");
        if (!valid.getAsBoolean()) return false;
        wire.ask(enable);
        holding = true;
        log.accept("Hold requested at existing current");
      }
      wire.ask("G91");
      if (c.on[3]) wire.ask("M83");
      if (c.robot) {
        robotChanged = true;
        wire.ask("M211 S0");
      }
    }
    if (!valid.getAsBoolean()) return false;
    if (!admit(d, valid)) return false;
    if (d[3] != 0 && !coldChanged) {
      coldChanged = true;
      wire.ask("M302 P1");
      checkCold(true);
    }
    if (d[2] != 0
        && zBase == 5
        && !zChanged
        && rpm[2] > zRPM
        && Math.abs(d[2]) > zRPM * DT * STEPS / 60) {
      zChanged = true;
      setZ(Math.ceil(rpm[2] * STEPS * 100 / (60 * steps[2])) / 100);
    }
    String line = gline(d);
    if (!valid.getAsBoolean()) return false;
    long sendTime = System.nanoTime();
    if (lastSend != 0) worstGap = Math.max(worstGap, sendTime - lastSend);
    lastSend = sendTime;
    segments++;
    wire.ask(line);
    plan.commit(d);
    sent(d);
    return true;
  }

  void finish() {
    if (!busy) return;
    wire.ask("M400");
    pending.clear();
    if (robotChanged) {
      wire.ask("M211 S1");
      require(protectedLimits(wire.ask("M211")), "Printer limits not restored");
      robotChanged = false;
    }
    if (coldChanged) {
      wire.ask("M302 P0");
      checkCold(false);
      coldChanged = false;
    }
    wire.ask("G90");
    if (c.on[3]) wire.ask("M82");
    if (zChanged) {
      setZ(zBase);
      zChanged = false;
    }
    verify();
    if (segments > 1)
      log.accept(
          fmt(
              "Stream   /   %d moves   /   %d mid-run waits   /   longest send gap %.0f ms",
              segments, fences, worstGap / 1e6));
    busy = false;
  }

  void emergency() {
    for (String cmd :
        new String[] {
          "M410",
          robotChanged ? "M211 S1" : "",
          coldChanged ? "M302 P0" : "",
          zChanged ? "M203 Z5.00" : "",
          "G90",
          c.on[3] ? "M82" : ""
        }) {
      if (!cmd.isEmpty())
        try {
          wire.urgent(cmd);
        } catch (Exception ignored) {
        }
    }
  }
}
