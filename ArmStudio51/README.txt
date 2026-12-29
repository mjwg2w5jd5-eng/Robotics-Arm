ArmStudio 5.1   /   Lucas's four-axis arm
Java desktop prototype for a dedicated heaterless SKR Mini E3 V3.0

START ON WINDOWS

1. Extract the whole folder. Keep your earlier version separately. To carry over measured limits and slider values, copy controls.properties from v5 with both apps closed. Recheck every value. Leave the robot off for simulation.
2. Install 64-bit Java 21 if needed. A Windows x64 Temurin 21 JDK installer is available at https://adoptium.net/temurin/releases/?version=21
   Choose Add to PATH and open a new terminal to check java -version. The app targets Java 17 or later. No Python, build step or firmware flash is needed.
3. Attach or pair the Xbox One controller. Double-click start.cmd. It always starts in simulation. If Xbox is offline, check Windows joy.cpl and cycle the slot in Setup.
4. Keep the app focused. Center sticks and release both triggers, bumpers and A. Press and hold Xbox A first. Try each control. Let go of A to end the request. Pressing A while deflected keeps motion locked until you release and center. Setup locks motion.
5. Adjust motor-shaft RPM with A released by dragging a slider or clicking its value. X, Y and Z can request up to 300 RPM. EM can request 40. These are software ceilings. Speed under load is unverified. Diagnostics offers individual tests in joint degrees or single-rack mm.

RETURN TO START

Each connection sets the starting pose for this session. First try it in simulation. Move more than one joint. Stop, release A and wait for standstill. On Control, center both sticks and release the triggers and bumpers. Hold A first, then tap Xbox Y once. Keep holding A until the return finishes. Each enabled motor moves toward its own starting position at the same time and stops independently. An already centered or disabled motor stays put. A gripper return can open or close the jaws. Keep it empty.

The Return speed control sets a separate motor-shaft speed for the turret and both links, including individual returns. Default 55 RPM, adjustable from 1 to 60 with A released. This can exceed your manual slider settings. Firmware limits still apply. The gripper returns at up to 3 RPM, or slower if its slider is lower. Start with a low return speed such as 3 RPM for unloaded testing and verify each motor alone before using them together. For an individually ordered path, use the Return to start buttons with A held.

Release A to cancel. Deflecting a stick, pressing a bumper or trigger, leaving Control or losing focus also cancels the group request. Let go of A, center controls, then hold A and tap Y again to restart. Y alone, Y held before A, a simultaneous initial A and Y press, or Y during motion will not start a return. Diagnostics retains the individual buttons. B and Esc request quick stop.

Queued travel can still finish after release. This does not retrace your movements, avoid obstacles or find physical home. Verify the entire combined sweep is clear first. The viewer shows commanded positions. If a motor skips, an axis is moved by hand, the board resets or the mechanism slips, do not use return. Secure the arm and establish a known starting pose. Reconnecting replaces zero.

CONTROLS AND CAD

LB / RB          XM    turret left / right       9:1
Left stick Y     YM    Link 1 down / up         36:1
Right stick Y    ZM    Link 2 down / up         25:1
LT / RT          EM    loosen / grip            12T module 0.8
Hold A, tap Y          return all enabled motors on Control
B or Esc               quick stop request

Drag the CAD view to orbit. Scroll to zoom. Right-drag or Shift-drag to pan. Reset view changes only the camera. The mesh is a tessellated, simplified export from your For render.step, with all 176 solids. No external CAD viewer required. It does not read replacement STEP files at runtime. The CAD pose represents zero, including when your physical starting pose differs. The scene uses inferred pivots, part groups, directions and opposed rack motion. Fixed mounting, shoulder at Y 0 Z 124.98 and elbow at Y 68.54 Z 287.09 in millimeters. Internal gears and fasteners are grouped for display. The illustration cannot verify calibration or clearance.

HARDWARE CHECKLIST

This build has been tested offline only. Start with secured, unloaded, uncoupled motors individually. Mechanically support the arm, remove any load, guard pinch points and have an independent cutoff within reach. Stay clear of the sweep. Do not rely on holding torque or the app as a brake. B and Esc request M410. Use the physical cutoff for emergencies. A USB failure may prevent software stopping. Never leave it energized unattended. Disconnect both USB and DC before wiring.

1. Close Pronterface, older versions and other serial tools. Check mechanical ratios, motor steps, microsteps, 100% Marlin speed and flow, driver cooling and correct wiring. Only one Z socket is needed. Use a fresh board session. This program expects a dedicated board with no heater or extruder.
2. Choose low RPM first, e.g. 3. Setup > Switch to hardware. Select the correct COM port (previously COM4) and baud (115200). Enable only the motor being checked. Enter the minimum and maximum safe travel measured from the current pose, leaving margins. Use negative values on the negative side and positive values on the positive side. Zero at both ends locks an axis. Check any saved numbers each time. Verify direction with a small unloaded test. Invert in Setup while disconnected if needed.
3. Leave printer limits in place initially. The permitted range is intersected with Marlin's available travel. At its minimum the negative side may be unavailable. Optional robot limits temporarily disable the printer travel checks globally during motion, so only use this after measuring all enabled joints on the dedicated rig. The software ranges remain enforced.
4. EM requires separate consent, non-volumetric operation and startup cold extrusion protection. It allows cold E movement temporarily. Never use this on a printer. A rack limit is no substitute for force sensing.
5. Confirm the supported starting pose, center the controller, release A and choose Connect. USB can reset the board. Read Diagnostics before testing. Start with a small unobstructed move, check direction and distance, then try a return. Increase speeds gradually only after verifying the mechanism can follow.
6. For shutdown release A, wait for standstill, support the mechanism, disconnect in Setup and remove USB and DC. Motor hold at existing driver settings is requested after the first motion. Drivers can stay energized and hot after disconnect. Standstill current may be reduced. There is no max-torque guarantee.
7. On a fault support the arm, use the cutoff as needed, fully power-cycle the board and restart. Check settings and position before reconnecting. Restoration after errors or power loss cannot be guaranteed.

IMPLEMENTATION

Requires Marlin Ender-3 emergency parser, M122 showing 16 microsteps on enabled drivers, 200 full steps per revolution and M92 values X80 Y80 Z400 E93 or X80 Y320 Z222.22 E8.89. The board is queried before motion. Marlin settings are not saved. Temporary Z5 increases use M203 with M503 readback. Other starting Z limits are respected. Robot travel mode uses M211. Gripper mode uses M302. Temporary overrides are restored and checked after normal stopping. M17 and M84 S0 request holding. The app leaves absolute positioning and, for EM, M82 after normal motion. No driver current change. The serial worker uses a rolling two-segment window for X, Y and Z motion. Before each refill it checks Marlin's M114 Count fields for stepper progress, allowing five microsteps of rounding and small-block merging. It does not use the projected coordinates as proof of progress. The controller counts are not encoder feedback. A full M400 wait is still used for normal stops, reversals, missing or lagging counters and gripper-only motion where the firmware has no E step counter. This limits command lead, not elapsed stopping time. USB delays, firmware synchronization and acceleration can still cause pauses. If motion is uneven, check Diagnostics after a steady one-axis run. Stream reports the number of moves, mid-run M400 waits and longest interval between sends. These are host statistics only.

Open the extracted folder in VS Code. Java sources are in src/arm. Studio is the Swing UI, Motion contains math and XInput, Session handles live control, Marlin handles serial commands, and Cad renders the mesh. Run tests.cmd for offline checks. Use build.cmd with a JDK to recompile and run tests before replacing the local jar. Delete controls.properties with the app closed to reset local preferences. No hardware selection, session zero or enable permission is persisted.

Libraries in lib are unmodified JNA 5.16.0 (Java Native Access contributors, https://github.com/java-native-access/jna) and jSerialComm 2.11.2 (Fazecast, Inc., https://github.com/Fazecast/jSerialComm). Distributed under Apache 2.0. See lib/Apache-2.0.txt and the embedded license notices.
