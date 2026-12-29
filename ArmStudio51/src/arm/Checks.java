package arm;

import static arm.Motion.*;

import java.util.*;
import java.util.regex.*;

/** Offline tests. Only fake controller and in-memory command transport are used. */
public final class Checks {
  static int checks;

  static void ok(boolean good, String what) {
    if (!good) throw new AssertionError(what);
    System.out.println("PASS  " + what);
    checks++;
  }

  static void reject(Runnable f, String what) {
    try {
      f.run();
    } catch (IllegalStateException e) {
      ok(true, what);
      return;
    }
    throw new AssertionError(what);
  }

  static class Board implements Marlin.Wire {
    List<String> sent = new ArrayList<>();
    double[] loc = {100, 110, 90, 5};
    String profile = "X80.00 Y320.00 Z222.22 E8.89", micro = "16 16 16 16";
    double z = 5;
    boolean protectedMode = true, cold = false, refuse = false;
    boolean noCounts, stall;
    Runnable after = () -> {};

    String countReport() {
      if (noCounts) return "";
      if (stall) return " Count X:0 Y:0 Z:0";
      double[] m = Marlin.fields(profile);
      return fmt(
          " Count X: %d Y:%d Z:%d",
          Math.round((loc[0] - 100) * m[0]),
          Math.round((loc[1] - 110) * m[1]),
          Math.round((loc[2] - 90) * m[2]));
    }

    public String ask(String line) {
      sent.add(line);
      after.run();
      if (line.startsWith("M203 Z") && !refuse) z = Double.parseDouble(line.substring(6));
      if (line.startsWith("M211 S")) protectedMode = line.endsWith("1");
      if (line.startsWith("M302 P")) cold = line.endsWith("1");
      if (line.startsWith("G1 ")) {
        Matcher m = Pattern.compile("([XYZE])(-?[0-9.]+)").matcher(line);
        while (m.find()) loc[AX.indexOf(m.group(1))] += Double.parseDouble(m.group(2));
      }
      return switch (line) {
        case "M115" ->
            "FIRMWARE_NAME:Marlin bugfix-2.0.x MACHINE_TYPE:Ender-3\nCap:EMERGENCY_PARSER:1\n";
        case "M503" ->
            "echo: M200 S0 D1.75\necho: M92 "
                + profile
                + "\necho: M203 X200.00 Y200.00 Z"
                + z
                + " E261.56\necho: M201 X1000 Y1000\n";
        case "M122" ->
            "X\tY\tZ\tE\nmsteps "
                + micro
                + "\n"
                + "Testing X connection... OK\n"
                + "Testing Y connection... OK\n"
                + "Testing Z connection... OK\n"
                + "Testing E connection... OK\n";
        case "M211" ->
            (protectedMode ? "M211 S1 ; ON" : "M211 S0 ; OFF")
                + "\nMin: X0.00 Y0.00 Z0.00 Max: X235.00 Y235.00 Z250.00\n";
        case "M114" ->
            fmt("X:%.2f Y:%.2f Z:%.2f E:%.2f%s\n", loc[0], loc[1], loc[2], loc[3], countReport());
        case "M302" -> "Cold extrudes are " + (cold ? "enabled" : "disabled") + " (min temp 170C)";
        default -> "";
      };
    }

    public void urgent(String line) {
      sent.add(line);
    }

    public void close() {}

    boolean moved() {
      return sent.stream().anyMatch(x -> x.startsWith("G1 "));
    }
  }

  static class Rig {
    Config c = Config.demo();
    Board b = new Board();
    Session s;
    Pad p;

    Rig() {
      c.robot = c.rack = true;
      s = new Session(c, cfg -> p, true, new double[] {45, 90, 300, 10}, x -> {});
      s.board = new Marlin(s.plan, b, x -> {});
    }

    void open() {
      s.board.inspect();
      s.ready = true;
      read(0, 0, 0, 0, 0);
    }

    void read(int mask, double ly, double ry, double lt, double rt) {
      p = Pad.decode(mask, ly, ry, lt, rt, c);
      s.update(true, false);
    }

    void neutral() {
      read(0, 0, 0, 0, 0);
      s.tick();
    }

    void hold() {
      read(4096, 0, 0, 0, 0);
    }

    void finish() {
      for (int n = 0; n < 1000 && s.target != null; n++) {
        hold();
        s.tick();
      }
      if (s.target != null) throw new AssertionError("Target never reached");
    }

    void jog(int i, double dist) {
      neutral();
      hold();
      s.request(i, dist, false);
      finish();
    }

    void home(int i) {
      neutral();
      hold();
      s.request(i, 0, true);
      finish();
    }
  }

  public static void main(String[] args) throws Exception {
    Rig r = new Rig();
    r.open();
    ok(!r.b.moved() && !r.b.sent.contains("M17 X Y Z E"), "Connect without movement");
    reject(() -> r.s.request(1, 1, false), "No command without A");
    r.read(4096, 1, 0, 0, 0);
    r.s.tick();
    ok(!r.s.permitted, "No arming with stick deflected");
    r.neutral();
    r.hold();
    reject(() -> r.s.request(0, 0, true), "No-op return blocked");
    reject(() -> r.s.request(1, 100, false), "Travel exceeded");
    r.read(4096 | 512, 1, 1, 0, 1);
    r.s.tick();
    ok(
        Arrays.equals(r.s.plan.pos, new int[] {144, 288, 960, 32}),
        "Simultaneous Xbox drive and correct steps");
    ok(
        r.b.sent.contains("M203 Z72.01") && r.b.cold && !r.b.protectedMode,
        "Temporary modes activated");
    r.neutral();
    ok(
        r.b.z == 5 && r.b.protectedMode && !r.b.cold && r.b.sent.contains("M400"),
        "Restore temporary modes");
    ok(
        r.b.sent.stream()
            .noneMatch(
                x ->
                    x.startsWith("M18")
                        || x.startsWith("M906")
                        || x.startsWith("M500")
                        || x.startsWith("G28")),
        "No release, current, EEPROM or homing writes");
    for (int i = 0; i < 4; i++) {
      int[] before = r.s.plan.pos.clone();
      before[i] = 0;
      r.home(i);
      ok(Arrays.equals(before, r.s.plan.pos), "Isolated return " + NAMES[i]);
      ok(
          Math.abs(r.b.loc[i] - new double[] {100, 110, 90, 5}[i]) < .0001,
          "Nonzero Marlin origin " + NAMES[i]);
    }
    r.jog(1, -2);
    ok(r.s.plan.pos[1] == -640, "Negative degree target");
    r.neutral();
    r.hold();
    r.s.request(1, 0, true);
    r.s.tick();
    ok(r.s.plan.pos[1] == -464, "Return capped at 55 RPM");
    r.neutral();
    r.hold();
    r.s.tick();
    ok(r.s.target == null && r.s.plan.pos[1] == -464, "A release cancels, no automatic resume");
    r.s.request(1, 0, true);
    r.s.update(false, false);
    r.s.tick();
    ok(!r.s.permitted && r.s.target == null, "Focus loss cancels");
    r.neutral();
    r.hold();
    r.s.request(1, 0, true);
    r.s.update(true, true);
    r.s.tick();
    ok(!r.s.permitted && r.s.target == null, "Tab switch cancels");
    r.neutral();
    r.hold();
    r.s.request(1, 0, true);
    r.read(4096, 0, 1, 0, 0);
    r.s.tick();
    ok(!r.s.permitted && r.s.target == null, "Stick movement cancels");
    r.home(1);
    ok(r.s.plan.initial(), "Interrupted return needs new request");
    r.jog(3, -.5);
    r.neutral();
    r.hold();
    r.s.request(3, 0, true);
    r.s.tick();
    ok(r.s.plan.pos[3] == -43, "Gripper return capped at 3 RPM");
    r.finish();
    ok(r.s.plan.initial(), "Rack return");
    r.neutral();
    r.hold();
    r.s.pulse = 0;
    reject(r.s::tick, "Stale UI");
    Rig lose = new Rig();
    lose.open();
    lose.hold();
    lose.read(4096, 1, 0, 0, 0);
    lose.b.after = () -> lose.p = Pad.decode(0, 0, 0, 0, 0, lose.c);
    lose.s.tick();
    ok(!lose.b.moved(), "Re-check live A after USB reads");
    Rig stop = new Rig();
    stop.open();
    stop.hold();
    stop.read(4096 | 8192, 0, 0, 0, 0);
    ok(stop.s.halt && stop.s.quit, "B stops session");
    Rig drift = new Rig();
    drift.open();
    drift.jog(1, 1);
    drift.b.loc[1] += 1;
    drift.b.sent.clear();
    reject(() -> drift.home(1), "Reject coordinate drift before return");
    ok(!drift.b.moved(), "Mismatch blocked before G1");
    Rig bad = new Rig();
    bad.b.micro = "16 8 16 16";
    reject(bad::open, "Unexpected microsteps");
    bad.b.micro = "16 16 16 16";
    bad.b.profile = "X80 Y320 Z400 E93";
    reject(bad::open, "Mixed calibration");
    bad.b.profile = "X80 Y80 Z400 E93";
    bad.b.cold = true;
    reject(bad::open, "Unexpected cold mode");
    bad.b.cold = false;
    bad.b.protectedMode = false;
    reject(bad::open, "Unexpected endstop mode");
    Rig stock = new Rig();
    stock.b.profile = "X80 Y80 Z400 E93";
    stock.c.flip[2] = true;
    stock.open();
    stock.jog(2, 1);
    ok(stock.b.sent.contains("M203 Z40.00") && stock.b.loc[2] < 90, "Stock calibration with flip");
    stock.home(2);
    ok(stock.s.plan.initial(), "Flipped axis return");
    Rig refuse = new Rig();
    refuse.open();
    refuse.b.refuse = true;
    reject(() -> refuse.jog(2, 2), "Unconfirmed Z limit rejected");
    refuse.s.board.emergency();
    ok(
        !refuse.b.moved() && refuse.b.sent.contains("M410") && refuse.b.sent.contains("M203 Z5.00"),
        "Fault cleanup");
    Rig limit = new Rig();
    limit.b.loc[1] = 0;
    limit.c.robot = false;
    limit.open();
    reject(() -> limit.jog(1, -1), "Printer travel intersection");
    limit.jog(1, 1);
    limit.home(1);
    ok(!limit.b.sent.contains("M211 S0"), "Printer limits preserved");
    Config empty = new Config();
    reject(empty::validate, "Empty channel list");
    empty.on[0] = true;
    reject(empty::validate, "Measured limits required");
    Config demo = Config.demo();
    reject(demo::validate, "Explicit rack consent");
    ok(Pad.decode(256 | 512, 0, 0, .8, .9, demo).axes()[3] == 0, "Opposed triggers");
    ok(Pad.decode(256 | 512, 0, 0, 0, 0, demo).axes()[0] == 0, "Opposed bumpers");
    Rig sim = new Rig();
    sim.s.board = null;
    sim.s.ready = true;
    sim.jog(0, 2);
    sim.home(0);
    ok(sim.s.plan.initial() && sim.b.sent.isEmpty(), "Offline simulation");
    Cad mesh = new Cad();
    Rig stream = new Rig();
    stream.open();
    stream.b.sent.clear();
    stream.hold();
    for (int n = 0; n < 50; n++) {
      stream.read(4096 | 512, 0, 0, 0, 0);
      stream.s.tick();
      if (stream.s.board.pending.size() > 2) throw new AssertionError("Stream queue too long");
    }
    ok(
        stream.b.sent.stream().filter(x -> x.startsWith("G1 ")).count() == 50
            && !stream.b.sent.contains("M400"),
        "50 continuous commands without mid-run M400");
    ok(
        stream.b.sent.stream().filter(x -> x.equals("M114")).count() >= 49,
        "Running step counts checked");
    stream.neutral();
    ok(
        Collections.frequency(stream.b.sent, "M400") == 1 && stream.s.board.pending.isEmpty(),
        "One drain at stream end");
    Rig backpressure = new Rig();
    backpressure.open();
    backpressure.hold();
    backpressure.read(4096 | 512, 0, 0, 0, 0);
    backpressure.s.tick();
    backpressure.s.tick();
    backpressure.b.stall = true;
    int[] queries = {0};
    backpressure.b.after =
        () -> {
          if (++queries[0] == 3) backpressure.b.stall = false;
        };
    backpressure.s.tick();
    ok(
        queries[0] == 4 && backpressure.s.plan.pos[0] == 432,
        "Lagging Count holds third segment until progress");
    backpressure.b.stall = true;
    backpressure.b.after = () -> backpressure.p = Pad.decode(0, 0, 0, 0, 0, backpressure.c);
    backpressure.s.tick();
    ok(
        backpressure.s.plan.pos[0] == 432 && backpressure.s.mustRelease,
        "A release under backpressure blocks refill");
    Rig fallback = new Rig();
    fallback.b.noCounts = true;
    fallback.open();
    fallback.hold();
    fallback.read(4096, 1, 0, 0, 0);
    fallback.b.sent.clear();
    fallback.s.tick();
    fallback.s.tick();
    fallback.s.tick();
    ok(
        fallback.b.sent.contains("M400") && fallback.s.board.warned,
        "Missing Count falls back to bounded motion");
    Rig all = new Rig();
    all.open();
    all.hold();
    all.read(4096 | 256, 1, -1, 0, 1);
    for (int j = 0; j < 4; j++) all.s.tick();
    all.neutral();
    all.b.sent.clear();
    int yMask = 0x8000, ay = 0x9000;
    all.read(yMask, 0, 0, 0, 0);
    all.s.tick();
    ok(all.s.target == null && !all.b.moved(), "Y alone does nothing");
    all.read(ay, 0, 0, 0, 0);
    all.s.tick();
    ok(all.s.target == null && !all.b.moved(), "Holding Y before A does not trigger");
    all.neutral();
    all.read(ay, 0, 0, 0, 0);
    all.s.tick();
    ok(all.s.target == null, "A must be armed before Y");
    all.neutral();
    all.hold();
    all.read(ay, 0, 0, 0, 0);
    ok(all.s.target != null && all.s.target.all(), "A then Y starts all");
    int[] start = all.s.plan.pos.clone();
    all.s.tick();
    ok(
        Arrays.equals(
            all.s.plan.pos,
            new int[] {start[0] + 176, start[1] - 176, start[2] + 176, start[3] - 10}),
        "55 RPM for X Y Z, 3 RPM rack, mixed signs");
    ok(all.b.sent.contains("M203 Z13.21"), "Return requests matching temporary Z feedrate");
    all.hold();
    all.s.tick();
    ok(all.s.target != null, "Y can be released while A stays down");
    all.neutral();
    int[] stopped = all.s.plan.pos.clone();
    all.hold();
    all.s.tick();
    ok(
        all.s.target == null && Arrays.equals(stopped, all.s.plan.pos),
        "Release cancels all without automatic restart");
    all.read(ay, 0, 0, 0, 0);
    all.finish();
    ok(
        all.s.plan.initial() && all.b.z == 5 && !all.b.cold && all.b.protectedMode,
        "All four at command origin, overrides restored");
    for (int i = 0; i < 4; i++)
      ok(
          Math.abs(all.b.loc[i] - new double[] {100, 110, 90, 5}[i]) < .0001,
          "All-return at nonzero firmware origin " + NAMES[i]);
    Rig slow = new Rig();
    slow.c.on[3] = false;
    slow.c.on[1] = false;
    slow.open();
    slow.c.homeRPM = 5;
    slow.jog(2, 2);
    slow.neutral();
    slow.hold();
    slow.read(ay, 0, 0, 0, 0);
    slow.s.tick();
    ok(
        slow.s.plan.pos[2] == toSteps(2, 2) - 16 && !slow.b.sent.contains("M302"),
        "Adjustable slow return, disabled channels skipped");
    slow.read(ay, 0, 1, 0, 0);
    slow.s.tick();
    ok(slow.s.target == null && !slow.s.permitted, "Stick deflection cancels all");
    slow.neutral();
    slow.hold();
    slow.read(ay, 0, 0, 0, 0);
    slow.s.update(false, false);
    slow.s.tick();
    ok(!slow.s.permitted && slow.s.target == null, "All-return cancels on focus loss");
    slow.neutral();
    slow.hold();
    slow.read(ay, 0, 0, 0, 0);
    slow.s.tick();
    slow.read(ay | 8192, 0, 0, 0, 0);
    ok(slow.s.halt && slow.s.quit, "B stops an active all-return");
    Rig repeat = new Rig();
    repeat.open();
    repeat.jog(0, 1);
    repeat.neutral();
    repeat.hold();
    repeat.read(ay, 0, 0, 0, 0);
    repeat.s.tick();
    repeat.read(ay, 0, 0, 0, 0);
    repeat.s.tick();
    ok(
        repeat.s.plan.initial() && repeat.s.target == null && !repeat.s.permitted,
        "Held combo cannot retrigger");
    ok(mesh.parts.length == 176, "CAD solids");
    int faces = Arrays.stream(mesh.parts).mapToInt(part -> part.faces().length / 3).sum();
    ok(faces == 145339, "CAD triangle count");
    Rig gone = new Rig();
    gone.open();
    gone.hold();
    gone.read(4096, 1, 0, 0, 0);
    gone.s.tick();
    gone.p = Pad.off();
    gone.s.update(true, false);
    ok(gone.s.halt && gone.s.quit, "Lost controller during movement stops hardware session");
    javax.swing.SwingUtilities.invokeAndWait(
        () -> {
          int[] buttons = {0};
          Studio ui = new Studio(mesh, cfg -> Pad.decode(buttons[0], 0, 0, 0, 0, cfg), true);
          ui.setSize(1440, 940);
          ui.s.plan.commit(new int[] {20, 20, 20, 4});
          var canvas = new java.awt.image.BufferedImage(1440, 940, 1);
          var graphics = canvas.createGraphics();
          ui.paint(graphics);
          for (int i = 0; i < 4; i++) {
            buttons[0] = 0;
            ui.s.update(true, false);
            buttons[0] = 4096;
            ui.s.update(true, false);
            ui.mx = 1270;
            ui.my = 281 + 154 * i;
            ui.hit().action().run();
            ok(
                ui.s.target != null && ui.s.target.axis() == i && ui.s.target.returning(),
                "Dashboard Return button " + NAMES[i]);
            ui.s.tick();
            ui.s.tick();
          }
          ok(ui.s.plan.initial(), "All dashboard returns reached zero");
          graphics.dispose();
        });
    System.out.println(checks + " checks passed.");
  }
}
