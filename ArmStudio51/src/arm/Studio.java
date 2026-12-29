package arm;

import static arm.Motion.*;

import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.time.LocalTime;
import java.util.*;
import java.util.List;
import javax.imageio.ImageIO;
import javax.swing.*;

@SuppressWarnings("serial")
public final class Studio extends JPanel {
  static final int W = 1440, H = 940;
  static final Color BLACK = g(11),
      INK = g(24),
      WHITE = g(252),
      PAPER = g(244),
      MID = g(98),
      FAINT = g(201),
      SILVER = g(173);

  static Color g(int n) {
    return new Color(n, n, n);
  }

  static final String[] UNIT = {"°", "°", "°", " mm"}, PORT = {"XM", "YM", "ZM", "EM"};
  static final String[] BIND = {"LB  /  RB", "Left stick   Y", "Right stick   Y", "LT  /  RT"};
  static final String[] NEG = {"Left", "Down", "Down", "Loosen"},
      POS = {"Right", "Up", "Up", "Grip"};
  final Config setup = new Config();
  final Input input;
  final Cad cad;
  final ArrayDeque<String> messages = new ArrayDeque<>();
  final double[] test = {1, 1, 1, .5};
  double[] rates = {45, 90, 20, 10};
  Session s;
  int page, drag = -1, mx = -1, my = -1, anchorX, anchorY;
  double zoom = 1, az = 2.54, el = .31, panX, panY, scale = 1, ox, oy;
  boolean orbit, pan, hardware, closing, blocked, zero, rendering, preview, modal;
  Cad.View lastView;
  BufferedImage image;
  JFrame window;
  String notice = "";
  long until;
  Graphics2D q;

  record Hit(Rectangle box, Runnable action) {}

  List<Hit> hits = new ArrayList<>();
  static final Path STORE = Path.of("controls.properties");

  Studio(Cad cad, Input xbox, boolean preview) {
    this.cad = cad;
    this.input = xbox;
    this.preview = preview;
    setBackground(BLACK);
    setPreferredSize(new Dimension(W, H));
    setFocusable(true);
    if (!preview) load();
    simulation();
    MouseAdapter mouse =
        new MouseAdapter() {
          public void mouseMoved(MouseEvent e) {
            point(e);
            setCursor(
                Cursor.getPredefinedCursor(
                    hit() != null ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
            repaint();
          }

          public void mousePressed(MouseEvent e) {
            point(e);
            requestFocusInWindow();
            Hit h = hit();
            if (h != null && SwingUtilities.isLeftMouseButton(e)) {
              try {
                h.action.run();
              } catch (RuntimeException ex) {
                log(ex.getMessage());
              }
            } else if (page == 0 && mx >= 30 && mx < 854 && my > 115 && my < 795) {
              pan = SwingUtilities.isRightMouseButton(e) || e.isShiftDown();
              orbit = !pan;
              anchorX = mx;
              anchorY = my;
            }
            repaint();
          }

          public void mouseDragged(MouseEvent e) {
            point(e);
            if (drag >= 0) slider(drag);
            if (orbit) {
              az += (mx - anchorX) * .009;
              el = Math.max(-1.5, Math.min(1.5, el + (my - anchorY) * .009));
            }
            if (pan) {
              panX += (mx - anchorX) * 1.82;
              panY += (my - anchorY) * 1.82;
            }
            anchorX = mx;
            anchorY = my;
            repaint();
          }

          public void mouseReleased(MouseEvent e) {
            if (drag >= 0) save();
            drag = -1;
            orbit = pan = false;
          }

          public void mouseWheelMoved(MouseWheelEvent e) {
            point(e);
            if (page == 0 && mx < 854)
              zoom =
                  Math.max(.35, Math.min(5, zoom * Math.pow(1.13, -e.getPreciseWheelRotation())));
          }
        };
    addMouseListener(mouse);
    addMouseMotionListener(mouse);
    addMouseWheelListener(mouse);
    getInputMap(WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke("ESCAPE"), "stop");
    getActionMap()
        .put(
            "stop",
            new AbstractAction() {
              public void actionPerformed(ActionEvent e) {
                stop();
              }
            });
  }

  void point(MouseEvent e) {
    mx = (int) ((e.getX() - ox) / scale);
    my = (int) ((e.getY() - oy) / scale);
  }

  Hit hit() {
    for (int j = hits.size() - 1; j >= 0; j--)
      if (hits.get(j).box.contains(mx, my)) return hits.get(j);
    return null;
  }

  void log(String line) {
    if (!SwingUtilities.isEventDispatchThread()) {
      SwingUtilities.invokeLater(() -> log(line));
      return;
    }
    notice = String.valueOf(line);
    until = System.nanoTime() + 4_500_000_000L;
    messages.addFirst(LocalTime.now().toString().substring(0, 8) + "     " + notice);
    if (messages.size() > 120) messages.removeLast();
  }

  // Only preferences are persisted. Travel approvals, session origins and live motor
  // selections are deliberately never reloaded.
  void save() {
    if (preview) return;
    Properties p = new Properties();
    p.setProperty("returnRPM", Double.toString(setup.homeRPM));
    p.setProperty("port", setup.port);
    p.setProperty("baud", "" + setup.baud);
    p.setProperty("slot", "" + setup.slot);
    p.setProperty("dead", "" + setup.dead);
    p.setProperty("trigger", "" + setup.trigger);
    for (int i = 0; i < 4; i++) {
      p.setProperty("rpm" + i, "" + rates[i]);
      p.setProperty("flip" + i, "" + setup.flip[i]);
      p.setProperty("lo" + i, "" + setup.lo[i]);
      p.setProperty("hi" + i, "" + setup.hi[i]);
    }
    try (OutputStream stream = Files.newOutputStream(STORE)) {
      p.store(stream, "ArmStudio 5.1");
    } catch (IOException e) {
      log("Cannot save settings");
    }
  }

  void load() {
    if (!Files.exists(STORE)) return;
    try (InputStream in = Files.newInputStream(STORE)) {
      Properties p = new Properties();
      p.load(in);
      double h = Double.parseDouble(p.getProperty("returnRPM", "55"));
      if (h >= 1 && h <= 60) setup.homeRPM = h;
      for (int i = 0; i < 4; i++) {
        double v = Double.parseDouble(p.getProperty("rpm" + i));
        if (v >= .5 && v <= CAP[i]) rates[i] = v;
        setup.flip[i] = Boolean.parseBoolean(p.getProperty("flip" + i));
        setup.lo[i] = Double.parseDouble(p.getProperty("lo" + i));
        setup.hi[i] = Double.parseDouble(p.getProperty("hi" + i));
      }
      setup.port = p.getProperty("port", "COM4");
      setup.baud = Integer.parseInt(p.getProperty("baud"));
      setup.slot = Integer.parseInt(p.getProperty("slot"));
      setup.dead = Double.parseDouble(p.getProperty("dead"));
      setup.trigger = Double.parseDouble(p.getProperty("trigger"));
      if (setup.slot < 0
          || setup.slot > 3
          || !(setup.dead >= .05
              && setup.dead <= .5
              && setup.trigger >= .02
              && setup.trigger <= .5)) throw new IOException();
    } catch (Exception e) {
      setup.slot = 0;
      setup.dead = .18;
      setup.trigger = .1;
      log("Check preferences");
    }
  }

  Config demo() {
    Config d = Config.demo();
    d.homeRPM = setup.homeRPM;
    d.slot = setup.slot;
    d.dead = setup.dead;
    d.trigger = setup.trigger;
    return d;
  }

  void simulation() {
    hardware = false;
    s = new Session(demo(), input, false, rates, this::log);
    if (!preview) s.start();
    else s.ready = true;
    log("Simulation ready");
  }

  void switchMode() {
    if (s != null && (s.busy || s.pad.a() || hardware && !s.done)) {
      log("Release A and disconnect first");
      return;
    }
    if (s != null) s.stop(false);
    hits.clear();
    s = null;
    zero = false;
    setup.robot = setup.rack = false;
    Arrays.fill(setup.on, false);
    if (!hardware) {
      hardware = true;
      page = 2;
      log("Measure travel and confirm session zero");
    } else {
      simulation();
      page = 0;
    }
  }

  void connect() {
    if (!hardware || s != null || modal) return;
    require(!blocked, "Restart after supporting and resetting the arm");
    setup.validate();
    require(zero, "Confirm session zero first");
    Pad p = input.read(setup);
    require(p.online() && p.neutral() && !p.a() && !p.b(), "Connect Xbox and release all controls");
    String ask =
        "Open "
            + setup.port
            + " and use the current pose as zero?\n\n"
            + "Support the unloaded arm. Verify measured travel, power cutoff and clear path.\n"
            + "USB can reset the board. No encoder feedback or automatic homing.\n"
            + "Motion requests hold at existing current. Drivers may stay hot after exit.\n";
    ask +=
        fmt(
            "A then Y returns all enabled motors together. Clear the path and empty the gripper.\n"
                + "Return uses %.1f shaft RPM independently of the sliders. Rack is limited to 3"
                + " RPM.\n",
            setup.homeRPM);
    if (setup.on[2]) ask += "Z5 may be raised temporarily. Check Link 2 RPM before moving.\n";
    if (setup.robot)
      ask += "Robot limits temporarily disable Marlin travel limits during motion.\n";
    if (setup.on[3]) ask += "Dedicated heaterless board only. Allows cold E motion temporarily.\n";
    if (JOptionPane.showOptionDialog(
            this,
            ask,
            "Connect dedicated robot",
            JOptionPane.YES_NO_OPTION,
            JOptionPane.WARNING_MESSAGE,
            null,
            new String[] {"Connect", "Cancel"},
            "Cancel")
        != 0) return;
    p = input.read(setup);
    require(p.online() && p.neutral() && !p.a() && !p.b(), "Release controller first");
    zero = false;
    save();
    s = new Session(setup, input, true, rates, this::log);
    s.start();
    log("Checking Marlin. Keep A released.");
  }

  void stop() {
    if (s == null) return;
    if (hardware) {
      s.stop(true);
      blocked = true;
      log("Quick stop requested. Support and reset arm.");
    } else {
      s.lock();
      s.mustRelease = true;
      log("Simulation paused. Release A.");
    }
  }

  boolean idle() {
    return s == null || s.ready && !s.busy && !s.pad.a() && !s.quit && s.target == null;
  }

  void changePage(int n) {
    if (s != null) s.lock();
    page = n;
    drag = -1;
    hits.clear();
    repaint();
  }

  void tick() {
    if (closing && (s == null || s.done)) {
      save();
      window.dispose();
      System.exit(0);
    }
    if (s != null && s.done && !closing) {
      hits.clear();
      if (hardware) {
        if (!s.fault.isBlank() && s.board != null && (s.board.busy || s.board.holding || s.halt))
          blocked = true;
        if (s.fault.isBlank()) log("Disconnected. Support arm before power off.");
        s = null;
        zero = false;
        setup.rack = setup.robot = false;
        page = 2;
      } else simulation();
    }
    if (s != null)
      s.update(
          !modal
              && !closing
              && window.isActive()
              && (window.getExtendedState() & Frame.ICONIFIED) == 0
              && page != 2
              && drag < 0,
          page == 1);
    if (page == 0) refresh();
    repaint();
  }

  Cad.View view() {
    return new Cad.View(az, el, zoom, panX, panY, s == null ? EMPTY : s.plan.pos);
  }

  static final int[] EMPTY = new int[4];
  final java.util.concurrent.ExecutorService painter =
      java.util.concurrent.Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "CAD renderer");
            t.setDaemon(true);
            t.setPriority(3);
            return t;
          });

  void refresh() {
    Cad.View v = view();
    if (rendering || v.equals(lastView)) return;
    lastView = v;
    rendering = true;
    painter.execute(
        () -> {
          BufferedImage next = cad.render(v);
          SwingUtilities.invokeLater(
              () -> {
                image = next;
                rendering = false;
                repaint();
              });
        });
  }

  void rate(int i, double val) {
    if (!idle()) return;
    rates[i] = val;
    if (s != null) s.rpm = rates.clone();
  }

  void slider(int i) {
    rate(i, Math.max(.5, Math.min(CAP[i], Math.round((mx - 911) * CAP[i] * 2 / 456) / 2.)));
  }

  void number(
      String name, double value, double lo, double hi, java.util.function.DoubleConsumer accept) {
    if (!idle()) return;
    if (s != null) s.lock();
    modal = true;
    try {
      String str =
          JOptionPane.showInputDialog(
              this, name + "  (" + lo + " to " + hi + ")", Double.toString(value));
      if (str == null) return;
      double v = Double.parseDouble(str.trim());
      require(v >= lo && v <= hi, "Value outside range");
      accept.accept(v);
      save();
    } finally {
      modal = false;
    }
  }

  void edit(Runnable action) {
    if (s != null || !hardware) return;
    zero = false;
    action.run();
    save();
  }

  void command(int i, double dist, boolean home) {
    if (s == null || page == 2) {
      log("Connect or enter simulation first");
      return;
    }
    s.request(i, dist, home);
  }

  // Drawing primitives in logical coordinates
  void box(int x, int y, int w, int h, int r, Color color) {
    q.setColor(color);
    q.fillRoundRect(x, y, w, h, r, r);
  }

  void line(int x, int y, int x2, int y2, float width, Color color) {
    q.setColor(color);
    q.setStroke(new BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
    q.drawLine(x, y, x2, y2);
  }

  void dot(int x, int y, int r, Color color) {
    q.setColor(color);
    q.fillOval(x - r, y - r, r * 2, r * 2);
  }

  void type(int x, int y, String value, int size, Color color, boolean bold, int align) {
    q.setFont(new Font("SansSerif", bold ? Font.BOLD : Font.PLAIN, size));
    q.setColor(color);
    q.drawString(value, x - align * q.getFontMetrics().stringWidth(value) / 2, y);
  }

  void text(int x, int y, String str, int sz, Color c) {
    type(x, y, str, sz, c, false, 0);
  }

  void title(int x, int y, String str, int sz, Color c) {
    type(x, y, str, sz, c, true, 0);
  }

  void end(int x, int y, String str, int sz, Color c) {
    type(x, y, str, sz, c, false, 2);
  }

  String trim(String str, int max) {
    return str.length() <= max ? str : str.substring(0, max - 1) + "…";
  }

  void hit(int x, int y, int w, int h, Runnable fn) {
    hits.add(new Hit(new Rectangle(x, y, w, h), fn));
  }

  void button(int x, int y, int w, int h, String label, boolean white, Runnable fn) {
    Color bg = white ? WHITE : g(41), fg = white ? BLACK : WHITE;
    if (fn != null && new Rectangle(x, y, w, h).contains(mx, my)) bg = white ? g(218) : g(71);
    box(x, y, w, h, 13, bg);
    type(x + w / 2, y + h / 2 + 5, label, 15, fn == null ? g(130) : fg, true, 1);
    if (fn != null) hit(x, y, w, h, fn);
  }

  void header() {
    line(46, 58, 60, 31, 6, WHITE);
    line(60, 31, 83, 44, 6, WHITE);
    line(83, 44, 80, 54, 4, WHITE);
    for (int[] u : new int[][] {{46, 58}, {60, 31}, {83, 44}}) {
      dot(u[0], u[1], 7, WHITE);
      dot(u[0], u[1], 3, BLACK);
    }
    line(36, 66, 58, 66, 4, WHITE);
    title(103, 58, "ArmStudio", 28, WHITE);
    box(277, 34, 49, 29, 10, g(38));
    title(287, 54, "5.1", 15, WHITE);
    String[] tabs = {"Control", "Diagnostics", "Setup"};
    box(493, 21, 455, 54, 26, INK);
    for (int i = 0; i < 3; i++) {
      int j = i, x = 498 + i * 149;
      if (page == i) box(x, 26, 147, 44, 22, WHITE);
      type(x + 73, 54, tabs[i], 16, page == i ? BLACK : SILVER, true, 1);
      hit(x, 23, 148, 52, () -> changePage(j));
    }
    Pad p = s != null ? s.pad : input.read(setup);
    dot(1082, 48, 5, p.online() ? WHITE : MID);
    text(1097, 54, p.online() ? "Xbox online" : "Xbox offline", 16, p.online() ? WHITE : SILVER);
    button(
        1230,
        25,
        178,
        46,
        hardware
            ? setup.port + (s == null ? "  /  Offline" : s.ready ? "  /  Online" : "  /  Checking")
            : "Simulation   ↗",
        false,
        () -> changePage(2));
  }

  void viewport() {
    box(32, 99, 823, 698, 30, INK);
    title(61, 142, "Assembly", 23, WHITE);
    text(61, 168, "For render.step    /    176 solids", 15, SILVER);
    button(
        603,
        121,
        95,
        40,
        "Side",
        false,
        () -> {
          az = Math.PI;
          el = 0;
          zoom = 1;
          panX = panY = 0;
        });
    button(
        707,
        121,
        120,
        40,
        "Reset view",
        false,
        () -> {
          az = 2.54;
          el = .31;
          zoom = 1;
          panX = panY = 0;
        });
    Shape old = q.getClip();
    q.clipRect(35, 179, 817, 553);
    q.setPaint(
        new RadialGradientPaint(437, 451, 414, new float[] {0, 1}, new Color[] {g(45), INK}));
    q.fillRect(33, 179, 820, 553);
    for (int x = 59; x < 845; x += 26) for (int y = 192; y < 725; y += 26) dot(x, y, 1, g(65));
    if (image != null) q.drawImage(image, 33, 174, 820, 560, null);
    else text(307, 457, "Loading assembly…", 18, WHITE);
    q.setClip(old);
    line(61, 735, 825, 735, 1, g(57));
    text(61, 771, "Drag to orbit     /     Scroll to zoom     /     Right-drag to pan", 15, SILVER);
    end(825, 771, "Commanded pose", 15, WHITE);
  }

  void controls() {
    viewport();
    box(874, 99, 534, 698, 30, PAPER);
    title(909, 146, "Motor control", 25, BLACK);
    button(
        1131,
        114,
        242,
        42,
        fmt("Return speed   %.1f RPM", setup.homeRPM),
        false,
        idle()
            ? () ->
                number(
                    "Joint return RPM, independent of sliders",
                    setup.homeRPM,
                    1,
                    60,
                    v -> {
                      setup.homeRPM = v;
                      if (s != null) s.c.homeRPM = v;
                    })
            : null);
    for (int i = 0; i < 4; i++) {
      int j = i, y = 169 + i * 154;
      line(909, y, 1371, y, 1, FAINT);
      boolean on = s != null && s.ready && s.c.on[i];
      String pos = on ? fmt("%+.2f%s", units(i, s.plan.pos[i]), UNIT[i]) : "Off";
      title(909, y + 39, NAMES[i], 21, BLACK);
      text(1032, y + 38, pos, 18, MID);
      double rpm = on ? s.speed(i) : rates[i];
      box(1250, y + 11, 123, 40, 12, WHITE);
      type(1311, y + 38, fmt("%.1f", rpm) + " RPM", 16, BLACK, true, 1);
      if (idle() && (s == null || on))
        hit(
            1247,
            y + 9,
            130,
            44,
            () -> number(NAMES[j] + " RPM", rates[j], .5, CAP[j], v -> rate(j, v)));
      int at = 911 + (int) (456 * rpm / CAP[i]);
      line(911, y + 74, 1367, y + 74, 5, g(205));
      line(911, y + 74, at, y + 74, 5, BLACK);
      dot(at, y + 74, 10, BLACK);
      dot(at, y + 74, 4, WHITE);
      if (idle() && (s == null || on))
        hit(
            898,
            y + 56,
            484,
            36,
            () -> {
              if (idle()) {
                drag = j;
                slider(j);
              }
            });
      text(909, y + 121, PORT[i] + "   /   " + BIND[i], 15, MID);
      Target current = on ? s.target : null;
      if (current != null && (current.axis() == i || (current.all() && s.plan.pos[i] != 0)))
        title(1118, y + 121, "Moving", 15, BLACK);
      button(
          1201,
          y + 96,
          172,
          40,
          "↶   Return to start",
          false,
          on ? () -> command(j, 0, true) : null);
    }
  }

  void diagnostics() {
    box(32, 99, 1376, 382, 26, PAPER);
    title(64, 145, "Position tests", 25, BLACK);
    text(
        276,
        144,
        "Center the controller, hold A and click a direction. Release A to cancel.",
        17,
        MID);
    int[] xx = {64, 254, 436, 706, 886, 1030, 1174};
    String[] heads = {
      "OUTPUT", "COMMANDED", "ALLOWED RANGE", "DISTANCE", "NEGATIVE", "POSITIVE", "SESSION ZERO"
    };
    for (int i = 0; i < 7; i++) title(xx[i], 189, heads[i], 13, MID);
    for (int i = 0; i < 4; i++) {
      int j = i, y = 207 + i * 65;
      line(64, y, 1373, y, 1, FAINT);
      boolean on = s != null && s.ready && s.c.on[i];
      title(64, y + 39, NAMES[i], 19, BLACK);
      text(254, y + 39, on ? fmt("%+.3f%s", units(i, s.plan.pos[i]), UNIT[i]) : "Off", 17, INK);
      text(
          436,
          y + 39,
          on
              ? fmt("%.2f to %.2f%s", units(i, s.plan.min[i]), units(i, s.plan.max[i]), UNIT[i])
              : "—",
          16,
          MID);
      button(
          706,
          y + 11,
          139,
          41,
          test[i] + UNIT[i],
          true,
          idle()
              ? () -> number("Test distance", test[j], .05, j == 3 ? 100 : 360, v -> test[j] = v)
              : null);
      button(886, y + 11, 123, 41, NEG[i], false, on ? () -> command(j, -test[j], false) : null);
      button(1030, y + 11, 123, 41, POS[i], false, on ? () -> command(j, test[j], false) : null);
      button(
          1174, y + 11, 194, 41, "Return to start", false, on ? () -> command(j, 0, true) : null);
    }
    box(32, 498, 1376, 299, 26, INK);
    title(64, 542, "Session log", 22, WHITE);
    end(1370, 541, "Open loop   /   No encoder feedback", 16, SILVER);
    int n = 0;
    for (String m : messages) {
      text(64, 581 + n * 26, trim(m, 120), 16, n == 0 ? WHITE : SILVER);
      if (++n == 8) break;
    }
  }

  void settings() {
    boolean editable = hardware && s == null;
    box(32, 99, 1376, 393, 26, PAPER);
    title(63, 144, "Travel from session zero", 25, INK);
    text(
        63,
        174,
        "Enter measured joint degrees and rack millimeters. Keep a margin before each stop. Zero"
            + " limits lock a channel.",
        16,
        MID);
    button(
        1139,
        122,
        235,
        45,
        hardware ? "Switch to simulation" : "Switch to hardware",
        false,
        this::switchMode);
    String[] labels = {
      "MOTOR", "PORT", "CHANNEL", "MINIMUM", "MAXIMUM", "DIRECTION", "TRANSMISSION"
    };
    int[] xs = {65, 240, 362, 542, 725, 918, 1138};
    for (int i = 0; i < 7; i++) title(xs[i], 217, labels[i], 13, MID);
    for (int i = 0; i < 4; i++) {
      int j = i, y = 229 + i * 62;
      line(64, y, 1375, y, 1, FAINT);
      title(65, y + 38, NAMES[i], 19, BLACK);
      text(241, y + 38, PORT[i], 16, MID);
      button(
          362,
          y + 11,
          129,
          40,
          setup.on[i] ? "Enabled" : "Off",
          !setup.on[i],
          editable ? () -> edit(() -> setup.on[j] = !setup.on[j]) : null);
      button(
          542,
          y + 11,
          145,
          40,
          setup.lo[i] + UNIT[i],
          true,
          editable
              ? () ->
                  edit(
                      () ->
                          number(
                              "Minimum",
                              setup.lo[j],
                              j == 3 ? -100 : -360,
                              0,
                              v -> setup.lo[j] = v))
              : null);
      button(
          725,
          y + 11,
          145,
          40,
          setup.hi[i] + UNIT[i],
          true,
          editable
              ? () ->
                  edit(
                      () ->
                          number(
                              "Maximum", setup.hi[j], 0, j == 3 ? 100 : 360, v -> setup.hi[j] = v))
              : null);
      button(
          918,
          y + 11,
          158,
          40,
          setup.flip[i] ? "Inverted" : "Normal",
          !setup.flip[i],
          editable ? () -> edit(() -> setup.flip[j] = !setup.flip[j]) : null);
      text(
          1138,
          y + 38,
          new String[] {"9 : 1", "36 : 1", "25 : 1", "12T  /  module 0.8"}[i],
          17,
          MID);
    }
    box(32, 510, 602, 287, 26, INK);
    title(62, 552, "Connection", 22, WHITE);
    button(
        62,
        574,
        152,
        43,
        setup.port,
        false,
        editable
            ? () ->
                edit(
                    () -> {
                      String p = JOptionPane.showInputDialog(this, "Port", setup.port);
                      if (p != null
                          && p.trim().toUpperCase(Locale.ROOT).matches("COM[1-9][0-9]{0,2}"))
                        setup.port = p.trim().toUpperCase(Locale.ROOT);
                    })
            : null);
    button(
        225,
        574,
        171,
        43,
        "Baud   " + setup.baud,
        false,
        editable ? () -> edit(() -> setup.baud = setup.baud == 115200 ? 250000 : 115200) : null);
    boolean change = editable || !hardware && idle();
    button(
        407,
        574,
        196,
        43,
        "Xbox slot   " + (setup.slot + 1),
        false,
        change
            ? () -> {
              setup.slot = (setup.slot + 1) % 4;
              if (s != null) {
                s.lock();
                s.c.slot = setup.slot;
              }
              save();
            }
            : null);
    button(
        62,
        632,
        260,
        43,
        fmt("Stick dead zone   %.0f%%", setup.dead * 100),
        false,
        change
            ? () ->
                number(
                    "Stick %",
                    setup.dead * 100,
                    5,
                    50,
                    v -> {
                      setup.dead = v / 100;
                      if (s != null) s.c.dead = setup.dead;
                    })
            : null);
    button(
        333,
        632,
        270,
        43,
        fmt("Trigger threshold   %.0f%%", setup.trigger * 100),
        false,
        change
            ? () ->
                number(
                    "Trigger %",
                    setup.trigger * 100,
                    2,
                    50,
                    v -> {
                      setup.trigger = v / 100;
                      if (s != null) s.c.trigger = setup.trigger;
                    })
            : null);
    button(
        62,
        697,
        541,
        61,
        !hardware
            ? "Simulation   /   Hardware disconnected"
            : s == null ? "Connect to Marlin" : s.quit ? "Disconnecting…" : "Disconnect",
        true,
        !hardware || s != null && s.quit
            ? null
            : () -> {
              if (s == null) connect();
              else s.stop(false);
            });
    box(652, 510, 756, 287, 26, INK);
    title(681, 552, "Hardware permissions", 22, WHITE);
    boolean[] checked = {setup.robot, setup.rack, zero};
    String[] desc = {
      "Use robot limits during moves. Overrides printer travel limits.",
      "Allow EM rack motion. Dedicated heaterless board only.",
      "Starting pose and measured limits verified. Arm supported."
    };
    for (int i = 0; i < 3; i++) {
      int j = i, y = 575 + i * 62;
      button(
          682,
          y,
          82,
          42,
          checked[i] ? "Yes" : "No",
          checked[i],
          editable
              ? () -> {
                if (j == 2) zero = !zero;
                else
                  edit(
                      () -> {
                        if (j == 0) setup.robot = !setup.robot;
                        else setup.rack = !setup.rack;
                      });
              }
              : null);
      text(784, y + 27, desc[i], 16, WHITE);
    }
  }

  void footer() {
    box(32, 815, 1376, 95, 27, INK);
    Pad p = s == null ? input.read(setup) : s.pad;
    dot(87, 862, 24, p.a() ? WHITE : g(54));
    type(87, 869, "A", 21, p.a() ? BLACK : WHITE, true, 1);
    String state =
        page == 2 ? "Setup" : s == null ? "Disconnected" : !s.ready ? "Checking" : s.gate.reason;
    title(131, 857, state, 20, WHITE);
    text(
        131,
        882,
        !p.online() ? "Check Xbox slot" : p.neutral() ? "Controls centered" : "Input detected",
        14,
        SILVER);
    line(330, 837, 330, 888, 1, g(65));
    String main =
        page == 2
            ? (hardware ? "Motion locked during setup" : "Simulation uses example travel")
            : "Hold A to drive. Center controls and tap Y to return all.";
    Target displaying = s == null ? null : s.target;
    if (displaying != null && displaying.all()) {
      main = "Returning all enabled motors    /    Keep holding A or release to cancel";
    } else if (displaying != null) {
      int k = displaying.axis();
      main =
          fmt(
              "%s  /  %.2f%s remaining     Release A to cancel",
              NAMES[k], Math.abs(units(k, displaying.end() - s.plan.pos[k])), UNIT[k]);
    }
    if (s != null && !s.note.isEmpty()) main = s.note;
    if (System.nanoTime() < until
        && !preview
        && displaying == null
        && !notice.startsWith("Stream   /")) main = notice;
    if (blocked) main = "Support arm, power-cycle the board and restart after fault.";
    title(367, 857, trim(main, 74), 17, WHITE);
    text(
        367,
        882,
        hardware
            ? "Session zero is an estimate. Support the arm. A release stops new commands."
            : "Simulation only. No commands are sent to the board.",
        15,
        SILVER);
    button(1143, 837, 231, 50, "■    Quick stop    /    B", true, this::stop);
  }

  protected void paintComponent(Graphics raw) {
    super.paintComponent(raw);
    q = (Graphics2D) raw.create();
    hits.clear();
    scale = Math.min(getWidth() / (double) W, getHeight() / (double) H);
    ox = (getWidth() - scale * W) / 2;
    oy = (getHeight() - scale * H) / 2;
    q.translate(ox, oy);
    q.scale(scale, scale);
    q.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
    q.setRenderingHint(
        RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
    q.setRenderingHint(
        RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
    header();
    if (page == 0) controls();
    if (page == 1) diagnostics();
    if (page == 2) settings();
    footer();
    q.dispose();
  }

  void launch() {
    window = new JFrame("ArmStudio 5.1   /   Xbox control");
    window.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
    window.setContentPane(this);
    window.pack();
    Rectangle b = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
    window.setSize(Math.min(b.width, 1458), Math.min(b.height, 983));
    window.setLocationRelativeTo(null);
    window.addWindowListener(
        new WindowAdapter() {
          public void windowDeactivated(WindowEvent e) {
            drag = -1;
            if (s != null) s.lock();
          }

          public void windowClosing(WindowEvent e) {
            closing = true;
            if (s != null) s.stop(false);
            log("Waiting for standstill and restoration");
          }
        });
    window.setVisible(true);
    new javax.swing.Timer(16, e -> tick()).start();
  }

  public static void main(String[] args) throws Exception {
    Locale.setDefault(Locale.US);
    Cad model = new Cad();
    if (args.length > 0 && args[0].equals("--preview")) {
      SwingUtilities.invokeAndWait(
          () -> {
            Studio ui = new Studio(model, c -> Pad.decode(0, 0, 0, 0, 0, c), true);
            ui.setSize(W, H);
            ui.image = model.render(ui.view());
            ui.s.update(true, false);
            for (int i = 0; i < 3; i++) {
              ui.page = i;
              BufferedImage out = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
              Graphics2D g = out.createGraphics();
              ui.paint(g);
              g.dispose();
              try {
                ImageIO.write(out, "png", new File("preview" + i + ".png"));
              } catch (IOException e) {
                throw new UncheckedIOException(e);
              }
            }
          });
      return;
    }
    Input xbox = new Xbox();
    SwingUtilities.invokeLater(() -> new Studio(model, xbox, false).launch());
  }
}
