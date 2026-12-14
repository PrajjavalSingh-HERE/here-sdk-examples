The VisualNavigator Rebind example app reproduces HERESUP-101742 and shows how an app can detect it, avoid it and recover from it.

**The problem:** a `VisualNavigator` stops drawing the route, the maneuver arrows and the location indicator for good when `stopRendering()` and `startRendering(mapView)` are called more than once while the `MapView` is not attached to its surface, for example while the app is in background. Guidance, voice instructions and the map itself keep working. Calling `stopRendering()` and `startRendering(mapView)` again does not help, not even after the app is back in foreground. Only a new `VisualNavigator` or restarting the app brings the route back.

The app follows the reported usage: one `MapView`, one `VisualNavigator`, the route set before `startRendering()`, and a rebind (`stopRendering()` + `startRendering(mapView)`) after each map scene load.

Workaround and proof
--------------------

**[WORKAROUND.md](WORKAROUND.md)** is the main document. It has:

- [Which part of the code is what](WORKAROUND.md#which-part-of-the-code-is-what): which methods in `MainActivity.java` are the workaround, detection and recovery for use in an app, and which are test-only.
- [What was tested](WORKAROUND.md#what-was-tested): every scenario, the script case and code that runs it, and the result on HERE SDK 4.27.3.
- [The workaround code](WORKAROUND.md#the-workaround-code): the tested code, copied unchanged with line numbers.
- [How to test](WORKAROUND.md#how-to-test): the commands, the expected results and how to check by hand.

In short, verified with HERE SDK 4.27.3.0.320643:

| Scenario | Observed |
|---|---|
| 1 rebind (`stopRendering()` + `startRendering(mapView)`) while in background | Route drawn again in foreground |
| 2 rebinds while in background | Route, maneuver arrows and location indicator not drawn; `isRendering()` stays `false` |
| Then: rebind again, `setRoute(null)` + `setRoute(route)`, or stop + clear route + set route + start | Not drawn |
| Then: a new `VisualNavigator` | Drawn again |
| 2 rebinds requested while in background, deferred until the `MapView` is attached | Route drawn again |
| Only `stopRendering()` while in background | The route is drawn again in foreground although rendering was stopped |

- **Workaround**: track the attach state with your own `MapViewLifecycleListener` and call `stopRendering()` / `startRendering()` only while the `MapView` is attached; defer it otherwise and do it, posted, after `onAttach()`.
- **Detection**: about 1.5 seconds after `onAttach()`, `isRendering()` must be `true`.
- **Recovery**: create a new `VisualNavigator`, set the route, start rendering and connect it to the location source.

Why it happens
--------------

1. When the app goes to background, the `MapView` loses its surface and detaches the `VisualNavigator`. The navigator forgets the `MapView`, but stays registered with it so that it is attached again later.
2. First rebind while detached: `stopRendering()` has no `MapView` to unregister from, `startRendering()` remembers the `MapView` again. The navigator is still registered, so this is harmless.
3. Second rebind while detached: `stopRendering()` unregisters the navigator. Because the `MapView` has no surface, the navigator is not detached and keeps remembering the `MapView`. `startRendering()` sees the same `MapView` and does nothing.
4. From now on the navigator is not registered with the `MapView`: it is never attached again, and every later `startRendering()` with the same `MapView` does nothing.

This explains the observations above; it is derived from the HERE SDK source code. It is an SDK defect, and a fix is in progress.

The app
-------

The app starts with the `CUSTOMER` strategy, which reproduces the problem. The workaround is the `SAFE` strategy: tap **Strategy**, or start the app with the intent extra `rebind_strategy=safe`.

Buttons:

- **Rebind**: `stopRendering()` + `startRendering(mapView)` with the current strategy.
- **Scene + rebind**: toggles day/night with `loadScene()` and rebinds in its callback.
- **Strategy**: switches between `CUSTOMER` (default, always rebind) and `SAFE` (the workaround: defer while detached).
- **New VisualNavigator**: the recovery.

The status line at the top shows the navigator number, `isRendering()`, whether the `MapView` is attached, the strategy and the result of the last check.

Intent extras (used by the run script): `rebind_strategy` (`customer`|`safe`), `bg_rebinds` (default 2), `bg_mode` (`rebind`|`scene`|`stop`), `auto_recover` (boolean), and `demo_action` (`recover`|`rebind`|`scene`|`check`|`set_route`|`customer_reset`, delivered to the running app).

All app logs use the tag `VNRebindExample`, for example `adb logcat -s VNRebindExample`. The SDK logs `Saving original normalized principal point` (tag `hsdk-visual-navigator`, INFO) when the navigator is attached and `Restoring normalized principal point` when it is detached. In the stuck state, the first one is missing after returning to foreground.

Build and run
-------------

1) Copy the AAR file of the HERE SDK for Android to the `app/libs` folder (tested: 4.27.3.0.320643). Keep only one HERE SDK AAR there.

2) Add your HERE SDK credentials to `local.properties` (not checked in):

```
here.access.key.id=YOUR_ACCESS_KEY_ID
here.access.key.secret=[REDACTED_PASSWORD]
```

3) Start an emulator or connect a device, then run:

```
./heresup_101742_run.sh                    # build, install, run all cases
./heresup_101742_run.sh --no-build         # reuse the last debug APK
./heresup_101742_run.sh --only customer_2  # one case
./heresup_101742_run.sh --serial <id>      # pick a device
./heresup_101742_run.sh --sdk fixed        # expectations for an AAR with the SDK fix
```

Results go to `heresup_runs/<timestamp>/`: one logcat file and screenshots per case, and `summary.txt` with the SDK mode and AAR name on the first line and one line per case.

Cases and expected results. `--sdk unfixed` (default) is for released SDKs up to at least 4.27.3; `--sdk fixed` is for an AAR built with the SDK fix:

| Case | App does in background | `--sdk unfixed` | `--sdk fixed` |
|---|---|---|---|
| control | nothing | OK | OK |
| customer_1 | 1 rebind | OK | OK |
| customer_2 | 2 rebinds | STUCK; extra rebind, `setRoute()` again and a full reset don't help; a new VisualNavigator recovers | OK |
| customer_5 | 5 rebinds | not run on 4.27.3 (expected: STUCK) | OK |
| safe_2 | 2 rebinds, deferred until attached | OK | OK |
| stop_bg | only `stopRendering()` (`bg_mode=stop`) | UNEXPECTED: renders again in foreground | STOPPED: stays stopped |
| customer_scene | 2 x `loadScene()`, rebind in the callback | info | info |

`stop_bg` covers a second effect of the same bug: without the fix, `stopRendering()` while the `MapView` is detached does not unregister the `VisualNavigator`, so it starts rendering again when the app returns to foreground although the app stopped it.

To test an SDK build with the fix, replace the AAR in `app/libs` (keep only one HERE SDK AAR) and run `./heresup_101742_run.sh --sdk fixed`. All cases should report `pass=YES`.

You can also open the project in Android Studio and use the buttons: start navigation, press Home, wait 3 seconds, return to the app.

Notes:

- Don't create HERE SDK objects such as `GeoCoordinates` in `static` or field initializers of the Activity: they are created before the HERE SDK is initialized and crash with `UnsatisfiedLinkError`.
- `MapError.OPERATION_CANCELLED` does not exist in HERE SDK 4.27.3.
