# Workaround for HERE SDK 4.27.3: verified code and how to check it yourself

This file lists only what was run and observed with HERE SDK **4.27.3.0.320643** (`heresdk-navigate-4.27.3.0.320643.release.aar`) on the Android Emulator (Apple M3 Pro host), with this example app. Every code block below is copied unchanged from [`app/src/main/java/com/here/visualnavigatorrebind/MainActivity.java`](app/src/main/java/com/here/visualnavigatorrebind/MainActivity.java); the logs and screenshots of the runs are in [`results/4.27.3.0.320643/`](results/4.27.3.0.320643/). The demo logging calls (`log(...)`) are part of the tested code and can be left out in an app.

## The problem in one paragraph

If `VisualNavigator.stopRendering()` followed by `VisualNavigator.startRendering(mapView)` is called two or more times while the `MapView` is not attached to its surface (here: while the app is in background), the route, the maneuver arrows and the navigation location indicator are not drawn anymore after the app returns to foreground. The map is still drawn. One such call while detached was harmless. Calling `stopRendering()` / `startRendering()` again, or setting the route again, did not bring the route back; a new `VisualNavigator` did.

## What was tested

| # | Scenario on 4.27.3 | Observed | Evidence (in `results/4.27.3.0.320643/`) |
|---|---|---|---|
| 1 | Nothing called while in background | Route drawn again in foreground | `20261212_132217/control.log`, `control_2_after_foreground.png` |
| 2 | 1 x `stopRendering()` + `startRendering()` while in background | Route drawn again | `20261212_132217/customer_1.log`, `customer_1_2_after_foreground.png` |
| 3 | 2 x `stopRendering()` + `startRendering()` while in background | Route, maneuver arrows and location indicator **not drawn**; `isRendering()` stays `false` | `20261214_125939/customer_2.log`, `customer_2_2_after_foreground.png` |
| 4 | After 3, in foreground: `stopRendering()` + `startRendering()` again | Not drawn | `customer_2_3_after_extra_rebind.png` |
| 5 | After 3: `setRoute(null)` + `setRoute(route)` | Not drawn | `customer_2_3b_after_set_route.png` |
| 6 | After 3: `stopRendering()`, `setRoute(null)`, `setRoute(route)`, `startRendering(mapView)` | Not drawn | `customer_2_3c_after_customer_reset.png` |
| 7 | After 3: new `VisualNavigator` (recovery below) | **Drawn again** immediately | `customer_2_4_after_recovery.png` |
| 8 | 2 x rebind requested while in background, **deferred until the `MapView` is attached** (workaround below) | **Drawn again** | `20261212_132217/safe_2.log`, `safe_2_2_after_foreground.png` |
| 9 | `loadScene()` while in background, rebind in its callback | Drawn again: the callbacks arrived only after the `MapView` was attached again | `20261212_132217/customer_scene.log` |
| 10 | Only `stopRendering()` while in background | The `VisualNavigator` **draws the route again** in foreground although it was stopped | `20261214_130025/stop_bg.log`, `stop_bg_2_after_foreground.png` |

In every run the `MapView` was detached before `Activity.onStop()` was called, and `MapView.isValid()` stayed `true` while detached (`startRendering()` never logged `Called with invalid MapView`).

## Step 1: know whether the `MapView` is attached

There is no getter for this. The app registers its own `MapViewLifecycleListener` and keeps a flag (`mapViewAttached`, line 149). `onAttach()` posts the follow-up work to the main thread instead of calling `VisualNavigator` methods inside the callback.

`MainActivity.java` lines 157-188:

```java
    private final MapViewLifecycleListener mapViewLifecycleListener = new MapViewLifecycleListener() {
        @Override
        public void onAttach(@NonNull MapViewBase mapViewBase) {
            mapViewAttached = true;
            log("[LIFECYCLE] MapView attached to its render target");
            // Don't call startRendering()/stopRendering() from inside this callback: the MapView
            // notifies all its lifecycle listeners (the VisualNavigator is one of them) in one pass,
            // and adding or removing a listener during that pass is not safe. Post instead.
            handler.post(MainActivity.this::onMapViewAttachedPosted);
        }

        @Override
        public void onDetach(@NonNull MapViewBase mapViewBase) {
            mapViewAttached = false;
            log("[LIFECYCLE] MapView detached from its render target");
        }

        @Override
        public void onPause() {
            log("[LIFECYCLE] MapView paused");
        }

        @Override
        public void onResume() {
            log("[LIFECYCLE] MapView resumed");
        }

        @Override
        public void onDestroy() {
            log("[LIFECYCLE] MapView destroyed");
        }
    };
```

It is registered once, right after `mapView.onCreate(...)`, line 253:

```java
mapView.addLifecycleListener(mapViewLifecycleListener);
```

## Step 2 (workaround): call `stopRendering()` / `startRendering()` only while attached

`requestRebind()` is what the app calls wherever it restarts rendering, for example in a `loadScene()` callback. While the `MapView` is detached it only remembers the request (`rebindPendingUntilAttach`, line 150). `strategy == Strategy.SAFE` is the demo switch between the customer's behaviour and the workaround; an app that always applies the workaround only needs the `!mapViewAttached` condition.

`MainActivity.java` lines 368-381:

```java
    private void requestRebind(String reason) {
        if (visualNavigator == null) {
            log("[REBIND] skipped, no VisualNavigator yet (" + reason + ")");
            return;
        }
        if (strategy == Strategy.SAFE && !mapViewAttached) {
            // Suggested mitigation: rebinding a detached MapView brings nothing. The VisualNavigator
            // is attached again together with the MapView, so do the rebind only after that.
            rebindPendingUntilAttach = true;
            log("[REBIND] deferred until the MapView is attached (" + reason + ")");
            return;
        }
        rebindNow(reason);
    }
```

`MainActivity.java` lines 383-395:

```java
    private void rebindNow(String reason) {
        if (visualNavigator == null) {
            return;
        }
        rebindCount++;
        boolean renderingBefore = visualNavigator.isRendering();
        visualNavigator.stopRendering();
        visualNavigator.startRendering(mapView);
        renderingStoppedByApp = false;
        log(String.format(Locale.US,
                "[REBIND] #%d stop+start (%s): attached=%b isRendering before=%b after=%b",
                rebindCount, reason, mapViewAttached, renderingBefore, visualNavigator.isRendering()));
    }
```

After the `MapView` is attached, the posted `onMapViewAttachedPosted()` does the pending rebind once, however many requests were made while detached, and schedules the check from step 3:

`MainActivity.java` lines 422-428:

```java
    private void onMapViewAttachedPosted() {
        if (rebindPendingUntilAttach) {
            rebindPendingUntilAttach = false;
            rebindNow("deferred until attach");
        }
        handler.postDelayed(() -> checkRendering("after attach"), CHECK_DELAY_MS);
    }
```

Tested as scenario 8: route drawn again.

## Step 3 (detection): check `isRendering()` after the `MapView` is attached

`isRendering()` is `false` right after `startRendering()` whenever the `MapView` is not attached yet, so the app checks it `CHECK_DELAY_MS` after `onAttach()` (line 116: `private static final long CHECK_DELAY_MS = 1500;`). While the app has not stopped rendering on purpose, `false` at that point means the route is not drawn. The `renderingStoppedByApp` branch only exists for scenario 10.

`MainActivity.java` lines 431-465:

```java
    private void checkRendering(String when) {
        if (visualNavigator == null) {
            return;
        }
        if (!mapViewAttached) {
            lastCheck = "skipped (" + when + ", detached)";
            log("[CHECK] " + when + ": SKIPPED, MapView is not attached");
            return;
        }
        if (renderingStoppedByApp) {
            if (visualNavigator.isRendering()) {
                lastCheck = "UNEXPECTED (" + when + ")";
                log("[CHECK] " + when + ": UNEXPECTED, VisualNavigator #" + navigatorGeneration
                        + " renders although the app called stopRendering()");
            } else {
                lastCheck = "STOPPED (" + when + ")";
                log("[CHECK] " + when + ": STOPPED, VisualNavigator #" + navigatorGeneration
                        + " does not render, as requested by stopRendering()");
            }
            updateStatus();
            return;
        }
        if (visualNavigator.isRendering()) {
            lastCheck = "OK (" + when + ")";
            log("[CHECK] " + when + ": OK, VisualNavigator #" + navigatorGeneration + " isRendering=true");
        } else {
            lastCheck = "STUCK (" + when + ")";
            log("[CHECK] " + when + ": STUCK, MapView attached but VisualNavigator #"
                    + navigatorGeneration + " isRendering=false (no route, no maneuver arrows)");
            if (autoRecover) {
                recoverWithNewVisualNavigator("auto, " + when);
            }
        }
        updateStatus();
    }
```

In the runs it reported `OK` in scenarios 1, 2, 7, 8 and 9 and `STUCK` in 3 to 6, matching the screenshots.

## Step 4 (recovery): replace the `VisualNavigator`

Stopping and starting the stuck instance again, or setting the route again, did not help (scenarios 4 to 6). A new instance did (scenario 7). `locationSimulator` is the location source of this app; an app with another location source must connect the new instance to it in place of the old one.

`MainActivity.java` lines 494-510:

```java
    private void recoverWithNewVisualNavigator(String reason) {
        if (route == null || locationSimulator == null) {
            log("[RECOVER] skipped, guidance not started yet");
            return;
        }
        int oldGeneration = navigatorGeneration;
        VisualNavigator oldNavigator = visualNavigator;
        if (oldNavigator != null) {
            // Does nothing when the old one is stuck; detaches it cleanly when it is not.
            oldNavigator.stopRendering();
        }
        visualNavigator = createVisualNavigator("recovery, " + reason);
        locationSimulator.setListener(visualNavigator);
        log("[RECOVER] replaced VisualNavigator #" + oldGeneration + " with #" + navigatorGeneration
                + " (" + reason + ")");
        handler.postDelayed(() -> checkRendering("after recovery"), CHECK_DELAY_MS);
    }
```

`MainActivity.java` lines 348-365:

```java
    private VisualNavigator createVisualNavigator(String reason) {
        VisualNavigator navigator;
        try {
            navigator = new VisualNavigator();
        } catch (InstantiationErrorException e) {
            throw new RuntimeException("Initialization of VisualNavigator failed: " + e.error.name());
        }
        navigatorGeneration++;
        renderingStoppedByApp = false;
        navigator.setEventTextListener(eventText -> Log.d(TAG, "[GUIDANCE] " + eventText.text));
        // Customer order: assign the route first, then start rendering.
        navigator.setRoute(route);
        navigator.startRendering(mapView);
        log(String.format(Locale.US,
                "[NAV] VisualNavigator #%d created (%s): attached=%b isRendering=%b",
                navigatorGeneration, reason, mapViewAttached, navigator.isRendering()));
        return navigator;
    }
```

## Not tested, so not part of this workaround

- Deferring a plain `stopRendering()` while the `MapView` is detached. Scenario 10 only shows the problem.
- Starting the recovery automatically from the check (`auto_recover=true`). In the runs, the check and the recovery were triggered as separate steps.
- Location sources other than `LocationSimulator`, for example `LocationEngine`.
- Re-applying custom settings of the old instance (colors, camera behavior, custom location indicator) to the new one. The app uses default settings.
- Real devices, and 5 rebinds while in background on 4.27.3.

## Check it yourself

Prerequisites: the 4.27.3 AAR as the only HERE SDK AAR in `app/libs`, HERE credentials in `local.properties` (see the README), and a running emulator or connected device.

```
./heresup_101742_run.sh --only customer_2    # scenarios 3 to 7
./heresup_101742_run.sh --no-build --only safe_2     # scenario 8, the workaround
./heresup_101742_run.sh --no-build --only stop_bg    # scenario 10
```

Expected lines in `heresup_runs/<timestamp>/summary.txt`:

```
customer_2      start=OK    expect=STUCK got=STUCK   rebind=STUCK set_route=STUCK reset=STUCK recovered=OK    ... pass=YES
safe_2          start=OK    expect=OK    got=OK      ... pass=YES
stop_bg         start=OK    expect=UNEXPECTED got=UNEXPECTED ... pass=YES
```

To watch it by hand: start the app and wait for the route. Tap **Strategy** until it shows `SAFE` (the workaround) or leave `CUSTOMER` (the reported behaviour). Press Home, wait about 4 seconds (the app rebinds twice while in background), and return. The status line at the top shows `last check: OK` or `STUCK`. In the `STUCK` state, **New VisualNavigator** brings the route back. In logcat (`adb logcat -s PRAJJAVAL hsdk-visual-navigator`), a working attach is visible as `Saving original normalized principal point` right before `[LIFECYCLE] MapView attached to its render target`; in the stuck state that line is missing.
