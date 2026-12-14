# Workaround for HERE SDK 4.27.3: what is tested, where the code is, how to test it

Tested with HERE SDK **4.27.3.0.320643** (`heresdk-navigate-4.27.3.0.320643.release.aar`) on the Android Emulator (Apple M3 Pro host). Every code block is copied unchanged from [`MainActivity.java`](app/src/main/java/com/here/visualnavigatorrebind/MainActivity.java), including its demo logging calls (`log(...)`), which an app can leave out.

## The problem

If `VisualNavigator.stopRendering()` followed by `VisualNavigator.startRendering(mapView)` is called two or more times while the `MapView` is not attached to its surface (for example while the app is in background), the route, the maneuver arrows and the navigation location indicator are not drawn anymore after the app returns to foreground. The map is still drawn.

## Which part of the code is what

| Part | Code in `MainActivity.java` | Use in an app? |
|---|---|---|
| Know whether the `MapView` is attached | `mapViewLifecycleListener` (lines 174-205), flag `mapViewAttached` (line 166), registered at line 270 | Yes, workaround |
| Defer the rebind while detached | `requestRebind()` (lines 385-398), flag `rebindPendingUntilAttach` (line 167) | Yes, workaround |
| Do the deferred rebind after attach | `onMapViewAttachedPosted()` (lines 439-445), `rebindNow()` (lines 400-412) | Yes, workaround |
| Detect the problem | `checkRendering()` (lines 448-482), `CHECK_DELAY_MS` (line 133) | Yes, detection |
| Recover without restarting the app | `recoverWithNewVisualNavigator()` (lines 511-527), `createVisualNavigator()` (lines 365-382) | Yes, recovery |
| Reproduce the problem | `onStop()` (lines 571-592) (rebinds while in background), strategy `CUSTOMER` | No, test only |
| Check what does not help | `setRouteAgain()` (lines 485-493), `customerReset()` (lines 497-508), `stopRenderingOnly()` (lines 417-425), `reloadSceneAndRebind()` (lines 427-437) | No, test only |
| Test tooling | `onNewIntent()` (lines 530-562) (actions from the script), buttons, status line, `heresup_101742_run.sh` | No, test only |

In `requestRebind()`, `strategy == Strategy.SAFE` is the demo switch between the reported behaviour (`CUSTOMER`) and the workaround (`SAFE`); an app that always applies the workaround only needs the `!mapViewAttached` condition. In `checkRendering()`, the `renderingStoppedByApp` branch only exists for scenario 10.

## What was tested

These are app-level tests, not unit tests: `heresup_101742_run.sh` installs this app on an emulator or device, starts it with intent extras, presses Home to send it to background, brings it back, sends actions (`demo_action`) to the running app, reads the app's log (tag `VNRebindExample`) and takes screenshots. The result of each step is the app's own check, `[CHECK] ... OK` or `STUCK`, and the screenshot.

| # | Script case | Scenario | Code in `MainActivity.java` | Result on 4.27.3 |
|---|---|---|---|---|
| 1 | `control` | nothing while in background | — | Route drawn again |
| 2 | `customer_1` | 1 rebind while in background | `onStop()` (lines 571-592), `requestRebind()` (lines 385-398), `rebindNow()` (lines 400-412) | Route drawn again |
| 3 | `customer_2` | 2 rebinds while in background (the problem) | `onStop()` (lines 571-592), `requestRebind()` (lines 385-398), `rebindNow()` (lines 400-412); checked by `checkRendering()` (lines 448-482) | **Not drawn**; `isRendering()` stays `false` |
| 4 | `customer_2, step 3` | after 3: rebind again in foreground | `onNewIntent()` (lines 530-562) → `requestRebind()` (lines 385-398) | Not drawn |
| 5 | `customer_2, step 3b` | after 3: `setRoute(null)` + `setRoute(route)` | `setRouteAgain()` (lines 485-493) | Not drawn |
| 6 | `customer_2, step 3c` | after 3: stop, clear route, set route, start (the customer's reset) | `customerReset()` (lines 497-508) | Not drawn |
| 7 | `customer_2, step 4` | after 3: **recovery** with a new `VisualNavigator` | `recoverWithNewVisualNavigator()` (lines 511-527), `createVisualNavigator()` (lines 365-382) | **Drawn again** |
| 8 | `safe_2` | 2 rebinds requested while in background, **deferred until attached (the workaround)** | `requestRebind()` (lines 385-398), `onMapViewAttachedPosted()` (lines 439-445), `rebindNow()` (lines 400-412) | **Drawn again** |
| 9 | `customer_scene` | `loadScene()` while in background, rebind in its callback | `reloadSceneAndRebind()` (lines 427-437), `requestRebind()` (lines 385-398) | Drawn again (callbacks arrived after re-attach) |
| 10 | `stop_bg` | only `stopRendering()` while in background | `stopRenderingOnly()` (lines 417-425) | Route **drawn again** although stopped |

This repository contains no recorded results. Run the tests yourself as described in [How to test](#how-to-test); each run writes its own logs and screenshots to `heresup_runs/<timestamp>/`.

Not tested, so not part of the workaround:

- Deferring a plain `stopRendering()` while detached. Scenario 10 only shows the problem.
- Starting the recovery automatically from the check (`auto_recover=true`). In the runs, the check and the recovery were separate steps.
- Location sources other than `LocationSimulator`, for example `LocationEngine`.
- Re-applying custom settings of the old `VisualNavigator` (colors, camera behavior, custom location indicator) to the new one. The app uses default settings.
- Real devices, and `customer_5` (5 rebinds) on 4.27.3.

## The workaround code

### Step 1: know whether the `MapView` is attached

There is no getter for this. Register your own `MapViewLifecycleListener` once, after `mapView.onCreate(...)` (line 270: `mapView.addLifecycleListener(mapViewLifecycleListener);`). `onAttach()` posts the follow-up work instead of calling `VisualNavigator` methods inside the callback.

[`MainActivity.java`](app/src/main/java/com/here/visualnavigatorrebind/MainActivity.java) lines 174-205, unchanged:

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

### Step 2: call `stopRendering()` / `startRendering()` only while attached

Call `requestRebind()` wherever the app restarts rendering today, for example in a `loadScene()` callback. While the `MapView` is detached it only remembers the request.

[`MainActivity.java`](app/src/main/java/com/here/visualnavigatorrebind/MainActivity.java) lines 385-398, unchanged:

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

[`MainActivity.java`](app/src/main/java/com/here/visualnavigatorrebind/MainActivity.java) lines 400-412, unchanged:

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

After attach, `onMapViewAttachedPosted()` does the pending rebind once and schedules the check from step 3 (scenario 8):

[`MainActivity.java`](app/src/main/java/com/here/visualnavigatorrebind/MainActivity.java) lines 439-445, unchanged:

```java
    private void onMapViewAttachedPosted() {
        if (rebindPendingUntilAttach) {
            rebindPendingUntilAttach = false;
            rebindNow("deferred until attach");
        }
        handler.postDelayed(() -> checkRendering("after attach"), CHECK_DELAY_MS);
    }
```

### Step 3: detection

`isRendering()` is `false` right after `startRendering()` whenever the `MapView` is not attached yet, so check it `CHECK_DELAY_MS` after `onAttach()` (line 133: `private static final long CHECK_DELAY_MS = 1500;`). `false` at that point means the route is not drawn. In the runs it reported `OK` in scenarios 1, 2, 7, 8 and 9 and `STUCK` in 3 to 6.

[`MainActivity.java`](app/src/main/java/com/here/visualnavigatorrebind/MainActivity.java) lines 448-482, unchanged:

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

### Step 4: recovery

Stopping and starting the stuck instance again, or setting the route again, does not help (scenarios 4 to 6). A new instance does (scenario 7). `locationSimulator` is this app's location source; connect the new instance to your own location source in place of the old one.

[`MainActivity.java`](app/src/main/java/com/here/visualnavigatorrebind/MainActivity.java) lines 511-527, unchanged:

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

[`MainActivity.java`](app/src/main/java/com/here/visualnavigatorrebind/MainActivity.java) lines 365-382, unchanged:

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

## How to test

Prerequisites: `heresdk-navigate-4.27.3.0.320643.release.aar` as the only HERE SDK AAR in `app/libs`, HERE credentials in `local.properties` (see the README), and a running emulator or a connected device.

| Command | Scenarios |
|---|---|
| `./heresup_101742_run.sh --only customer_2` | 3, 4, 5, 6, 7 |
| `./heresup_101742_run.sh --no-build --only safe_2` | 8, the workaround |
| `./heresup_101742_run.sh --no-build --only stop_bg` | 10 |
| `./heresup_101742_run.sh` | all, including 1, 2 and 9 |

Expected lines in `heresup_runs/<timestamp>/summary.txt`:

```
customer_2      start=OK    expect=STUCK got=STUCK   rebind=STUCK set_route=STUCK reset=STUCK recovered=OK    ... pass=YES
safe_2          start=OK    expect=OK    got=OK      ... pass=YES
stop_bg         start=OK    expect=UNEXPECTED got=UNEXPECTED ... pass=YES
```

By hand: start the app and wait for the route. Leave the strategy at `CUSTOMER` to see the problem, or tap **Strategy** until it shows `SAFE` for the workaround. Press Home, wait about 4 seconds (the app rebinds twice while in background), and return. The status line shows `last check: OK` or `STUCK`; in the `STUCK` state, **New VisualNavigator** brings the route back. In logcat (`adb logcat -s VNRebindExample hsdk-visual-navigator`), a working attach shows `Saving original normalized principal point` right before `[LIFECYCLE] MapView attached to its render target`; in the stuck state that line is missing.
