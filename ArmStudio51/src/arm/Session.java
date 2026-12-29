package arm;

import static arm.Motion.*;

import java.util.concurrent.locks.LockSupport;
import java.util.function.*;

/** Single-writer worker shared by simulation and supervised hardware sessions. */
final class Session implements Runnable {
  final Plan plan;
  final Config c;
  final Input input;
  final boolean hardware;
  final Consumer<String> log;
  final Gate gate = new Gate();
  volatile Pad pad = Pad.off();
  volatile boolean ready, done, quit, halt, busy, mustRelease;
  volatile String fault = "", note = "";
  volatile Target target;
  volatile double[] rpm;
  volatile long pulse;
  volatile boolean permitted;
  volatile int generation;
  volatile Marlin board;
  volatile boolean diagnostics;
  long lastTick;
  boolean previousY;

  Session(Config config, Input input, boolean hw, double[] rates, Consumer<String> logger) {
    c = config;
    hardware = hw;
    this.input = input;
    plan = new Plan(c);
    rpm = rates.clone();
    log = logger;
  }

  void start() {
    new Thread(this, "ArmStudio - motion").start();
  }

  void lock() {
    permitted = false;
    target = null;
    generation++;
    gate.reset();
  }

  void stop(boolean quick) {
    lock();
    if (quick) halt = true;
    quit = true;
  }

  // The UI timer owns the gate. A stalled UI cannot sustain a motion request.
  void update(boolean focused, boolean tests) {
    long now = System.nanoTime();
    if (lastTick != 0 && now - lastTick > 145_000_000L) lock();
    lastTick = now;
    if (diagnostics != tests) {
      lock();
      diagnostics = tests;
    }
    Pad p = input.read(c);
    boolean yEdge = p.y() && !previousY;
    previousY = p.y();
    pad = p;
    if (hardware && ready && busy && !p.online()) {
      stop(true);
      log.accept("Xbox disconnected during motion");
      return;
    }
    if (p.b() && ready) {
      if (hardware) stop(true);
      else {
        lock();
        mustRelease = true;
        gate.reason = "Stopped";
      }
      return;
    }
    if (mustRelease) {
      lock();
      if (!p.a()) mustRelease = false;
    }
    boolean ok = focused && ready && !done && !quit && !halt && !mustRelease;
    if (target != null && (!p.a() || !p.neutral() || !p.online() || !ok)) {
      lock();
      log.accept("Position request canceled");
    }
    boolean old = gate.armed;
    gate.update(p, ok);
    if (old && !gate.armed) generation++;
    permitted = gate.armed;
    pulse = now;
    // Require a separate Y press after A has armed at neutral. No queued retries.
    if (yEdge && ok && !tests && target == null) {
      if (!old || !permitted || !p.neutral() || busy) {
        log.accept("Wait for standstill, center controls, hold A, then tap Y");
      } else if (plan.initial()) {
        log.accept("Already at session start");
      } else {
        generation++;
        target = new Target(-1, 0, true);
        log.accept("Returning enabled motors to session start. Keep holding A.");
      }
    }
  }

  void request(int i, double delta, boolean returning) {
    require(
        ready && permitted && pad.neutral() && pad.a() && !mustRelease && !quit,
        "Center controls, then hold Xbox A");
    require(!busy && target == null, "Wait for standstill");
    Target t = plan.target(i, delta, returning);
    generation++;
    target = t;
    log.accept(NAMES[i] + (returning ? " returning to session start" : " position test"));
  }

  double speed(int i) {
    return board == null || !ready ? rpm[i] : Math.min(rpm[i], board.cap[i]);
  }

  boolean valid(int seq, Target expected, int[] d, Pad initial) {
    if (!permitted || quit || halt || mustRelease || seq != generation || expected != target)
      return false;
    if (System.nanoTime() - pulse > 155_000_000L)
      throw new IllegalStateException("UI heartbeat expired");
    Pad live = input.read(c);
    if (!live.online() || live.b()) throw new IllegalStateException("Xbox lost or stop pressed");
    if (!live.a() || (expected != null && !live.neutral())) {
      mustRelease = true;
      return false;
    }
    if (expected == null) {
      for (int i = 0; i < 4; i++)
        if (d[i] != 0
            && (d[i] * live.axes()[i] <= 0
                || Math.abs(live.axes()[i]) + .025 < Math.abs(initial.axes()[i]))) return false;
    }
    return permitted && seq == generation && target == expected && !quit && !halt && !mustRelease;
  }

  void drain() {
    if (board != null) board.finish();
    if (busy) plan.clear();
    busy = false;
  }

  void tick() {
    int seq = generation;
    Target t = target;
    if (!permitted || mustRelease || quit || halt || (diagnostics && t == null)) {
      note = "";
      drain();
      plan.clear();
      return;
    }
    if (System.nanoTime() - pulse > 155_000_000L)
      throw new IllegalStateException("UI heartbeat expired");
    Pad p = input.read(c);
    if (!p.online() || p.b()) throw new IllegalStateException("Xbox lost or stop pressed");
    if (!p.a() || (t != null && !p.neutral())) {
      mustRelease = true;
      drain();
      return;
    }
    double[] speeds = new double[4];
    for (int i = 0; i < 4; i++) {
      speeds[i] = speed(i);
      if (t != null && t.returning() && i < 3 && c.on[i]) {
        require(c.homeRPM >= 1 && c.homeRPM <= 60, "Invalid return speed");
        speeds[i] = Math.min(c.homeRPM, board == null ? CAP[i] : board.cap[i]);
      }
    }
    int[] d = plan.next(p, speeds, t);
    if (!any(d)) {
      boolean clipped = false;
      for (int i = 0; i < 4; i++)
        if (c.on[i]
            && ((p.axes()[i] > 0 && plan.pos[i] == plan.max[i])
                || (p.axes()[i] < 0 && plan.pos[i] == plan.min[i]))) clipped = true;
      note = clipped ? "Travel limit" : "";
      if (p.neutral() && t == null || clipped) drain();
      return;
    }
    note = "";
    busy = true;
    BooleanSupplier check = () -> valid(seq, t, d, p);
    if (board == null) {
      if (check.getAsBoolean()) plan.commit(d);
    } else if (!board.move(d, speeds, check)) {
      drain();
      return;
    }
    if (t != null && t.done(plan)) {
      target = null;
      mustRelease = true;
      drain();
      log.accept(
          t.name() + (t.returning() ? " at commanded start" : " test complete") + "  /  release A");
    }
  }

  public void run() {
    try {
      if (hardware) {
        c.validate();
        board = new Marlin(plan, new Marlin.USB(c, () -> halt), log);
        if (quit) return;
        board.inspect();
      }
      if (quit) return;
      ready = true;
      long next = 0;
      while (!quit) {
        long now = System.nanoTime();
        if (now >= next || (!permitted && busy)) {
          tick();
          // Maintain a small lead on Marlin. The counter check in move() gates each refill.
          // Simulation always advances on real-time 60 ms ticks.
          long interval = board != null && board.streaming() ? 55_000_000L : 60_000_000L;
          next = Math.max(now + interval, System.nanoTime() + 2_000_000L);
        } else LockSupport.parkNanos(4_000_000);
      }
      if (halt) throw new IllegalStateException("Quick stop");
      drain();
    } catch (Throwable e) {
      ready = false;
      fault = String.valueOf(e.getMessage());
      if (board != null && (board.busy || board.holding || halt)) board.emergency();
      log.accept("Stopped  /  " + fault);
    } finally {
      ready = false;
      try {
        if (board != null) board.wire.close();
      } finally {
        done = true;
      }
    }
  }
}
