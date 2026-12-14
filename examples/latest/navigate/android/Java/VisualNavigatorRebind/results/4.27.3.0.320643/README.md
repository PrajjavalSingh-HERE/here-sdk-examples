# Test results: HERE SDK 4.27.3.0.320643

Runs of the [VisualNavigatorRebind](../../README.md) example on the Android Emulator (Apple M3 Pro host) with `heresdk-navigate-4.27.3.0.320643.release.aar`. Each `.log` file contains the app log lines (tag `PRAJJAVAL`), the `VisualNavigator` attach/detach lines (tag `hsdk-visual-navigator`) and the SDK version line from the full logcat of that case; process and thread IDs are removed. Screenshots: `<case>_1_before_background.png`, `<case>_2_after_foreground.png`, and for the stuck case the steps after it.

| Run | Cases | What it shows |
|---|---|---|
| `20261212_132217` | control, customer_1, customer_2, safe_2, customer_scene | 0 and 1 rebind while in background are harmless; 2 rebinds leave the route undrawn (`customer_2.log`: `[CHECK] after attach: STUCK`); the deferred rebind (`safe_2`, the workaround) works; rebinding in a `loadScene()` callback started in background worked because the callbacks arrived after re-attach. This run has no `summary.txt`: the script version used then misreported customer_2 as OK, while its log and screenshot show STUCK. |
| `20261214_125939` | customer_2 | After the stuck state: rebind again (`_3`), `setRoute(null)` + `setRoute(route)` (`_3b`) and stop + clear route + set route + start (`_3c`) don't help; a new `VisualNavigator` does (`_4`). |
| `20261214_130025` | stop_bg | `stopRendering()` alone while in background: the route is drawn again in foreground. |

See [WORKAROUND.md](../../WORKAROUND.md) for the scenario table and the tested code.
