/*
 * Copyright (C) 2019-2026 HERE Europe B.V.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * SPDX-License-Identifier: Apache-2.0
 * License-Filename: LICENSE
 */

package com.here.visualnavigatorrebind;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Button;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.here.sdk.core.GeoCoordinates;
import com.here.sdk.core.engine.AuthenticationMode;
import com.here.sdk.core.engine.LogControl;
import com.here.sdk.core.engine.LogLevel;
import com.here.sdk.core.engine.SDKNativeEngine;
import com.here.sdk.core.engine.SDKOptions;
import com.here.sdk.core.errors.InstantiationErrorException;
import com.here.sdk.mapview.MapMeasure;
import com.here.sdk.mapview.MapScheme;
import com.here.sdk.mapview.MapView;
import com.here.sdk.mapview.MapViewBase;
import com.here.sdk.mapview.MapViewLifecycleListener;
import com.here.sdk.navigation.LocationSimulator;
import com.here.sdk.navigation.LocationSimulatorOptions;
import com.here.sdk.navigation.VisualNavigator;
import com.here.sdk.routing.Route;
import com.here.sdk.routing.RoutingEngine;
import com.here.sdk.routing.RoutingOptions;
import com.here.sdk.routing.Waypoint;
import com.here.sdk.units.core.utils.EnvironmentLogger;
import com.here.sdk.units.core.utils.PermissionsRequestor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;

/**
 * HERESUP-101742: shows how a VisualNavigator can stop drawing the route and the maneuver arrows
 * for good, how an app can detect that, how to avoid it and how to recover from it.
 *
 * <p>What the app does, following the customer's pattern:
 * <ul>
 *   <li>One MapView and one VisualNavigator; the route is set before {@code startRendering()}.</li>
 *   <li>"Rebind" = {@code stopRendering()} followed by {@code startRendering(mapView)}, as the
 *       customer does after every map scene load.</li>
 *   <li>Repro: when the Activity is stopped (app in background, map surface released), the app
 *       rebinds {@link #EXTRA_BG_REBINDS} times. With two rebinds while the MapView is detached,
 *       the VisualNavigator is no longer registered with the MapView, and later rebinds on the same
 *       MapView are ignored: after returning to foreground there is no route and no maneuver
 *       arrow, and {@code isRendering()} stays false.</li>
 *   <li>Detection: our own MapViewLifecycleListener; shortly after the MapView is attached,
 *       {@code isRendering()} must be true.</li>
 *   <li>Avoidance ("safe" strategy): while the MapView is detached, rebinds are deferred until it
 *       is attached again.</li>
 *   <li>Recovery: create a new VisualNavigator, set the route and start rendering.</li>
 * </ul>
 *
 * <p>Code map: which part is the workaround and which part only tests (see WORKAROUND.md):
 * <ul>
 *   <li>Workaround, for use in an app: {@code mapViewLifecycleListener} (tracks whether the
 *       MapView is attached), {@code requestRebind()} (defers a rebind while detached),
 *       {@code onMapViewAttachedPosted()} (does the deferred rebind after attach),
 *       {@code rebindNow()} (stopRendering() + startRendering()).</li>
 *   <li>Detection, for use in an app: {@code checkRendering()}.</li>
 *   <li>Recovery, for use in an app: {@code recoverWithNewVisualNavigator()},
 *       {@code createVisualNavigator()}.</li>
 *   <li>Test only, reproduces the problem: {@code onStop()} schedules the rebinds while in
 *       background; the CUSTOMER strategy rebinds without deferring.</li>
 *   <li>Test only, checks what does not help: {@code setRouteAgain()} (set the route again),
 *       {@code customerReset()} (stop, clear route, set route, start), {@code stopRenderingOnly()}
 *       (only stopRendering() while in background), {@code reloadSceneAndRebind()} (rebind in a
 *       loadScene() callback).</li>
 *   <li>Test only, tooling: {@code onNewIntent()} (actions sent by heresup_101742_run.sh), the
 *       buttons and the status line.</li>
 * </ul>
 *
 * <p>The tests are app-level tests on an emulator or device, not unit tests:
 * heresup_101742_run.sh installs this app, drives it over adb and reads its log.
 *
 * <p>All demo logs use the tag {@value #TAG}. The run script heresup_101742_run.sh drives the
 * scenarios with the intent extras below.
 */
public class MainActivity extends AppCompatActivity {

    static final String TAG = "VNRebindExample";

    // Optional intent extras, read in onCreate().
    /** "customer" (default): always rebind. "safe": defer rebinds while the MapView is detached. */
    static final String EXTRA_STRATEGY = "rebind_strategy";
    /** Number of rebinds done while the Activity is stopped. Default 2. 0 disables the repro. */
    static final String EXTRA_BG_REBINDS = "bg_rebinds";
    /**
     * "rebind" (default): plain rebinds in background. "scene": load a scene, rebind in its
     * callback. "stop": only stopRendering(), the app wants the VisualNavigator to stay stopped.
     */
    static final String EXTRA_BG_MODE = "bg_mode";
    /** true: recover automatically with a new VisualNavigator when the check finds it stuck. */
    static final String EXTRA_AUTO_RECOVER = "auto_recover";
    /**
     * Delivered through onNewIntent(): "recover", "rebind", "scene", "check", "set_route"
     * (setRoute(null) + setRoute(route)) or "customer_reset" (stop + clear route + set route + start).
     */
    static final String EXTRA_ACTION = "demo_action";

    // By then the surface of the stopped Activity is released and the MapView is detached.
    private static final long BACKGROUND_FIRST_REBIND_DELAY_MS = 1000;
    private static final long BACKGROUND_REBIND_STEP_MS = 1000;
    // Time after an attach, start or recovery before isRendering() is checked.
    private static final long CHECK_DELAY_MS = 1500;
    private static final long STATUS_INTERVAL_MS = 1000;

    // Alexanderplatz, Berlin -> Potsdam: long enough not to arrive during a test run.
    // Kept as plain doubles: a GeoCoordinates is a native object, and creating one in a static or
    // field initializer runs before the HERE SDK has loaded its native library (UnsatisfiedLinkError).
    private static final double START_LAT = 52.520798;
    private static final double START_LON = 13.409408;
    private static final double DESTINATION_LAT = 52.398860;
    private static final double DESTINATION_LON = 13.065660;

    private enum Strategy { CUSTOMER, SAFE }

    private final EnvironmentLogger environmentLogger = new EnvironmentLogger();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private PermissionsRequestor permissionsRequestor;
    private MapView mapView;
    private TextView statusText;
    private Button strategyButton;

    private RoutingEngine routingEngine;
    private Route route;
    private VisualNavigator visualNavigator;
    private int navigatorGeneration = 0;
    private LocationSimulator locationSimulator;

    private Strategy strategy = Strategy.CUSTOMER;
    private int backgroundRebinds = 2;
    private boolean backgroundSceneMode = false;
    private boolean backgroundStopMode = false;
    private boolean autoRecover = false;

    // Attach state as reported by our own MapViewLifecycleListener.
    private boolean mapViewAttached = false;
    private boolean rebindPendingUntilAttach = false;
    private boolean nightScheme = false;
    private int rebindCount = 0;
    private String lastCheck = "-";
    // True after the app called only stopRendering(): the VisualNavigator must then not render.
    private boolean renderingStoppedByApp = false;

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

    private final Runnable statusTicker = new Runnable() {
        @Override
        public void run() {
            updateStatus();
            handler.postDelayed(this, STATUS_INTERVAL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        environmentLogger.logEnvironment("Java");
        readConfig(getIntent());

        if (SDKNativeEngine.getSharedInstance() == null) {
            initializeHERESDK();
            setupMapView(null);
        } else {
            setupMapView(savedInstanceState);
        }
        handleAndroidPermissions();
    }

    private void readConfig(Intent intent) {
        strategy = "safe".equalsIgnoreCase(intent.getStringExtra(EXTRA_STRATEGY))
                ? Strategy.SAFE : Strategy.CUSTOMER;
        backgroundRebinds = Math.max(0, intent.getIntExtra(EXTRA_BG_REBINDS, 2));
        backgroundSceneMode = "scene".equalsIgnoreCase(intent.getStringExtra(EXTRA_BG_MODE));
        backgroundStopMode = "stop".equalsIgnoreCase(intent.getStringExtra(EXTRA_BG_MODE));
        autoRecover = intent.getBooleanExtra(EXTRA_AUTO_RECOVER, false);
        log(String.format(Locale.US,
                "[CONFIG] strategy=%s bg_rebinds=%d bg_mode=%s auto_recover=%b",
                strategy, backgroundRebinds, backgroundStopMode ? "stop" : backgroundSceneMode ? "scene" : "rebind", autoRecover));
    }

    private void initializeHERESDK() {
        // Set them in local.properties, see app/build.gradle.
        String accessKeyID = getString(R.string.here_access_key_id);
        String accessKeySecret = getString(R.string.here_access_key_secret);
        if (accessKeyID.startsWith("YOUR_") || accessKeySecret.startsWith("YOUR_")) {
            Log.e(TAG, "[CONFIG] HERE credentials missing: set here.access.key.id and "
                    + "here.access.key.secret in local.properties.");
            showDialog("HERE credentials missing",
                    "Set here.access.key.id and here.access.key.secret in local.properties and rebuild.");
        }
        AuthenticationMode authenticationMode = AuthenticationMode.withKeySecret(accessKeyID, accessKeySecret);
        SDKOptions options = new SDKOptions(authenticationMode);
        try {
            Context context = this;
            SDKNativeEngine.makeSharedInstance(context, options);
        } catch (InstantiationErrorException e) {
            throw new RuntimeException("Initialization of HERE SDK failed: " + e.error.name());
        }
        // INFO level makes the VisualNavigator's own attach/detach visible in logcat:
        // "Saving original normalized principal point" (attach) and "Restoring ..." (detach).
        LogControl.enableLoggingToConsole(LogLevel.LOG_LEVEL_INFO);
    }

    private void setupMapView(Bundle savedInstanceState) {
        setContentView(R.layout.activity_main);
        mapView = findViewById(R.id.map_view);
        mapView.onCreate(savedInstanceState);
        mapView.addLifecycleListener(mapViewLifecycleListener);

        statusText = findViewById(R.id.status_text);
        strategyButton = findViewById(R.id.strategy_button);
        Button rebindButton = findViewById(R.id.rebind_button);
        Button sceneButton = findViewById(R.id.scene_button);
        Button recoverButton = findViewById(R.id.recover_button);

        rebindButton.setOnClickListener(v -> requestRebind("button"));
        sceneButton.setOnClickListener(v -> reloadSceneAndRebind("button"));
        recoverButton.setOnClickListener(v -> recoverWithNewVisualNavigator("button"));
        strategyButton.setOnClickListener(v -> {
            strategy = strategy == Strategy.CUSTOMER ? Strategy.SAFE : Strategy.CUSTOMER;
            log("[CONFIG] strategy changed to " + strategy);
            updateStatus();
        });

        handler.removeCallbacks(statusTicker);
        handler.post(statusTicker);
    }

    private void handleAndroidPermissions() {
        permissionsRequestor = new PermissionsRequestor(this);
        permissionsRequestor.request(new PermissionsRequestor.ResultListener() {

            @Override
            public void permissionsGranted() {
                loadMapScene();
            }

            @Override
            public void permissionsDenied() {
                Log.e(TAG, "Permissions denied by user.");
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        permissionsRequestor.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    private void loadMapScene() {
        mapView.getMapScene().loadScene(MapScheme.NORMAL_DAY, mapError -> {
            // MapError has no OPERATION_CANCELLED in 4.27.3, so every error is handled here.
            if (mapError != null) {
                Log.e(TAG, "Loading map failed: mapError: " + mapError.name());
                return;
            }
            MapMeasure mapMeasureZoom = new MapMeasure(MapMeasure.Kind.DISTANCE_IN_METERS, 10000);
            mapView.getCamera().lookAt(new GeoCoordinates(START_LAT, START_LON), mapMeasureZoom);
            if (route == null) {
                calculateRoute();
            }
        });
    }

    private void calculateRoute() {
        try {
            routingEngine = new RoutingEngine();
        } catch (InstantiationErrorException e) {
            throw new RuntimeException("Initialization of RoutingEngine failed: " + e.error.name());
        }

        routingEngine.calculateRoute(
                new ArrayList<>(Arrays.asList(
                        new Waypoint(new GeoCoordinates(START_LAT, START_LON)),
                        new Waypoint(new GeoCoordinates(DESTINATION_LAT, DESTINATION_LON)))),
                new RoutingOptions(),
                (routingError, routes) -> {
                    if (routingError != null || routes == null || routes.isEmpty()) {
                        Log.e(TAG, "[NAV] route calculation failed: " + routingError);
                        return;
                    }
                    route = routes.get(0);
                    startGuidance();
                });
    }

    private void startGuidance() {
        visualNavigator = createVisualNavigator("initial");

        try {
            locationSimulator = new LocationSimulator(route, new LocationSimulatorOptions());
        } catch (InstantiationErrorException e) {
            throw new RuntimeException("Initialization of LocationSimulator failed: " + e.error.name());
        }
        locationSimulator.setListener(visualNavigator);
        locationSimulator.start();

        log("[NAV] guidance started, route length " + route.getLengthInMeters() + " m");
        handler.postDelayed(() -> checkRendering("after start"), CHECK_DELAY_MS);
    }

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

    // Customer pattern: stopRendering() + startRendering(mapView), e.g. after a scene load.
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

    // stopRendering() alone while the MapView is detached must stop rendering for good: the
    // VisualNavigator must not start rendering again when the MapView is attached again. Without
    // the SDK fix it does, because it stays registered with the MapView.
    private void stopRenderingOnly(String reason) {
        if (visualNavigator == null) {
            return;
        }
        visualNavigator.stopRendering();
        renderingStoppedByApp = true;
        log(String.format(Locale.US, "[STOP] stopRendering() only (%s): attached=%b isRendering after=%b",
                reason, mapViewAttached, visualNavigator.isRendering()));
    }

    private void reloadSceneAndRebind(String reason) {
        nightScheme = !nightScheme;
        MapScheme scheme = nightScheme ? MapScheme.NORMAL_NIGHT : MapScheme.NORMAL_DAY;
        log("[SCENE] loadScene " + scheme + " (" + reason + "), attached=" + mapViewAttached);
        mapView.getMapScene().loadScene(scheme, mapError -> {
            log("[SCENE] loaded " + scheme + " error=" + mapError + " attached=" + mapViewAttached);
            if (mapError == null) {
                requestRebind("scene loaded, " + reason);
            }
        });
    }

    private void onMapViewAttachedPosted() {
        if (rebindPendingUntilAttach) {
            rebindPendingUntilAttach = false;
            rebindNow("deferred until attach");
        }
        handler.postDelayed(() -> checkRendering("after attach"), CHECK_DELAY_MS);
    }

    // Suggested detection: once the MapView is attached, an active VisualNavigator must render.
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

    // Test: does assigning the route again bring the route back? Same VisualNavigator, no rebind.
    private void setRouteAgain(String reason) {
        if (visualNavigator == null || route == null) {
            return;
        }
        visualNavigator.setRoute(null);
        visualNavigator.setRoute(route);
        log(String.format(Locale.US, "[SETROUTE] setRoute(null) + setRoute(route) (%s): attached=%b isRendering after=%b",
                reason, mapViewAttached, visualNavigator.isRendering()));
    }

    // Test: the customer's own recovery attempt, all on the same VisualNavigator:
    // stopRendering(), clear the route, assign the route, startRendering(mapView).
    private void customerReset(String reason) {
        if (visualNavigator == null || route == null) {
            return;
        }
        visualNavigator.stopRendering();
        visualNavigator.setRoute(null);
        visualNavigator.setRoute(route);
        visualNavigator.startRendering(mapView);
        renderingStoppedByApp = false;
        log(String.format(Locale.US, "[RESET] stop + setRoute(null) + setRoute(route) + start (%s): attached=%b isRendering after=%b",
                reason, mapViewAttached, visualNavigator.isRendering()));
    }

    // Suggested recovery without restarting the process.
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

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String action = intent.getStringExtra(EXTRA_ACTION);
        log("[INTENT] onNewIntent action=" + action);
        if (action == null) {
            return;
        }
        handler.post(() -> {
            switch (action) {
                case "recover":
                    recoverWithNewVisualNavigator("intent");
                    break;
                case "rebind":
                    requestRebind("intent");
                    break;
                case "scene":
                    reloadSceneAndRebind("intent");
                    break;
                case "check":
                    checkRendering("on request");
                    break;
                case "set_route":
                    setRouteAgain("intent");
                    break;
                case "customer_reset":
                    customerReset("intent");
                    break;
                default:
                    log("[INTENT] unknown action " + action);
            }
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        log("[ACTIVITY] onStart");
    }

    @Override
    protected void onStop() {
        super.onStop();
        log("[ACTIVITY] onStop");
        if (visualNavigator == null || backgroundRebinds == 0) {
            return;
        }
        // Repro: the customer rebinds after each scene load (day/night, tunnel), which can happen
        // while the app is in background. Each step is logged with the attach state at that time.
        for (int i = 1; i <= backgroundRebinds; i++) {
            final String reason = "background " + i + "/" + backgroundRebinds;
            handler.postDelayed(() -> {
                log("[REPRO] " + reason + ": attached=" + mapViewAttached);
                if (backgroundStopMode) {
                    stopRenderingOnly(reason);
                } else if (backgroundSceneMode) {
                    reloadSceneAndRebind(reason);
                } else {
                    requestRebind(reason);
                }
            }, BACKGROUND_FIRST_REBIND_DELAY_MS + (i - 1) * BACKGROUND_REBIND_STEP_MS);
        }
    }

    @Override
    protected void onPause() {
        mapView.onPause();
        super.onPause();
    }

    @Override
    protected void onResume() {
        mapView.onResume();
        super.onResume();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (locationSimulator != null) {
            locationSimulator.stop();
        }
        mapView.removeLifecycleListener(mapViewLifecycleListener);
        mapView.onDestroy();
        super.onDestroy();
        if (isFinishing()) {
            disposeHERESDK();
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        mapView.onSaveInstanceState(outState);
        super.onSaveInstanceState(outState);
    }

    private void disposeHERESDK() {
        SDKNativeEngine sdkNativeEngine = SDKNativeEngine.getSharedInstance();
        if (sdkNativeEngine != null) {
            sdkNativeEngine.dispose();
            SDKNativeEngine.setSharedInstance(null);
        }
    }

    private void updateStatus() {
        if (statusText == null) {
            return;
        }
        boolean rendering = visualNavigator != null && visualNavigator.isRendering();
        statusText.setText(String.format(Locale.US,
                "VisualNavigator #%d  isRendering=%b\n"
                        + "MapView attached=%b  strategy=%s\n"
                        + "background rebinds=%d (%s)  rebinds done=%d\n"
                        + "last check: %s",
                navigatorGeneration, rendering, mapViewAttached, strategy,
                backgroundRebinds, backgroundStopMode ? "stop" : backgroundSceneMode ? "scene" : "rebind", rebindCount, lastCheck));
        strategyButton.setText("Strategy: " + strategy);
    }

    private static void log(String message) {
        Log.i(TAG, message);
    }

    private void showDialog(String title, String message) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(message).show();
    }
}
