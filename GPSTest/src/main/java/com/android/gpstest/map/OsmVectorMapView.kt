/*
 * Copyright (C) 2026 GPSTest Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.gpstest.map

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.location.Location
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import androidx.core.content.ContextCompat
import com.android.gpstest.Application
import com.android.gpstest.R
import com.android.gpstest.library.util.MathUtils
import com.android.gpstest.library.util.PreferenceUtil
import com.google.android.material.card.MaterialCardView
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.RasterLayer
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.style.sources.RasterSource
import org.maplibre.android.style.sources.TileSet
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Reusable MapLibre-backed HD Vector OSM map controller shared between the OSM flavor
 * and the Google flavor's OSM layer toggle.
 *
 * Supports:
 * - Native compass appearing on two-finger rotation and resetting to North-Up on tap
 * - Upright, non-rotating landmark & street labels via vector tiles
 * - Native-DPI HD vector tiles (OpenFreeMap Light/Dark) + @2x HD satellite in Accuracy mode
 * - Automatic dark mode following app preferences
 * - Real-time location dot, horizontal accuracy circle, ground truth marker, error & path lines
 */
class OsmVectorMapView(
    private val context: Context,
    private val modeProvider: () -> String,
    private val allowGroundTruthChangeProvider: () -> Boolean,
    private val groundTruthLocationProvider: () -> Location?,
    private val onMapTapLocation: (Location) -> Unit
) {
    val rootView: FrameLayout
    val mapView: MapView
    private var mapLibreMap: MapLibreMap? = null
    private var myLocationButton: MaterialCardView? = null
    private var loadingCover: View? = null
    private var styleReadyForReveal: Boolean = false

    private var currentDarkTheme: Boolean = false
    private var currentStyleMode: String = ""
    private var gotFix: Boolean = false
    private var lastLocation: Location? = null
    private var lastMapTouchTime: Long = 0L
    private var rotateWithCompass: Boolean = false
    private var isStarted: Boolean = false
    private var isResumed: Boolean = false

    private var pendingCameraLatLng: LatLng? = null
    private var pendingCameraZoom: Double? = null

    private var groundTruthLocation: Location? = null
    private val pathSegments: MutableList<List<Point>> = ArrayList()
    private var currentErrorLinePoints: List<Point>? = null

    init {
        MapLibre.getInstance(context.applicationContext)
        val initialDark = PreferenceUtil.darkTheme(Application.app, Application.prefs)
        val bgColor = if (initialDark) Color.parseColor("#121212") else Color.parseColor("#F5F5F5")
        rootView = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(bgColor)
        }
        val mapOptions = MapLibreMapOptions.createFromAttributes(context).apply {
            pixelRatio(context.resources.displayMetrics.density)
            foregroundLoadColor(bgColor)
            textureMode(true)
        }
        mapView = MapView(context, mapOptions).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(bgColor)
        }
        mapView.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) {
                lastMapTouchTime = System.currentTimeMillis()
            }
            false
        }
        rootView.addView(mapView)
        loadingCover = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(bgColor)
            visibility = if (initialDark) View.VISIBLE else View.GONE
        }
        rootView.addView(loadingCover)
        addMyLocationButton()
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun addMyLocationButton() {
        val dark = PreferenceUtil.darkTheme(Application.app, Application.prefs)
        val card = MaterialCardView(context).apply {
            radius = dp(4).toFloat()
            cardElevation = dp(3).toFloat()
            setCardBackgroundColor(if (dark) Color.parseColor("#E6262626") else Color.parseColor("#E6FFFFFF"))
            val lp = FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.END)
            lp.setMargins(0, dp(12), dp(12), 0)
            layoutParams = lp
        }
        val btn = ImageButton(context).apply {
            setImageResource(R.drawable.ic_my_location_24)
            imageTintList = ColorStateList.valueOf(if (dark) Color.WHITE else Color.parseColor("#616161"))
            background = null
            contentDescription = context.getString(R.string.gps_map_title)
            setOnClickListener {
                lastMapTouchTime = System.currentTimeMillis()
                lastLocation?.let { loc ->
                    mapLibreMap?.animateCamera(
                        CameraUpdateFactory.newCameraPosition(
                            CameraPosition.Builder()
                                .target(LatLng(loc.latitude, loc.longitude))
                                .zoom(MapConstants.CAMERA_INITIAL_ZOOM.toDouble())
                                .bearing(0.0)
                                .build()
                        )
                    )
                }
            }
        }
        card.addView(btn, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        rootView.addView(card)
        myLocationButton = card
    }

    fun onCreate(savedInstanceState: Bundle?) {
        mapView.onCreate(savedInstanceState)
        mapView.addOnDidFinishRenderingMapListener { fully ->
            if (styleReadyForReveal && fully) {
                revealMapSmoothly()
            }
        }
        mapView.getMapAsync { map ->
            mapLibreMap = map
            configureUiSettings(map)
            loadStyleIfNeeded(force = true)

            map.addOnMapClickListener { latLng ->
                lastMapTouchTime = System.currentTimeMillis()
                if (modeProvider() == MapConstants.MODE_ACCURACY && allowGroundTruthChangeProvider()) {
                    val loc = Location("OnMapClick").apply {
                        latitude = latLng.latitude
                        longitude = latLng.longitude
                    }
                    addGroundTruthMarker(loc)
                    onMapTapLocation(loc)
                    true
                } else {
                    false
                }
            }

            map.addOnCameraMoveStartedListener { reason ->
                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                    lastMapTouchTime = System.currentTimeMillis()
                }
            }

            val pendingLatLng = pendingCameraLatLng
            val pendingZoom = pendingCameraZoom
            if (pendingLatLng != null) {
                map.cameraPosition = CameraPosition.Builder()
                    .target(pendingLatLng)
                    .zoom(pendingZoom ?: MapConstants.CAMERA_INITIAL_ZOOM.toDouble())
                    .build()
                pendingCameraLatLng = null
                pendingCameraZoom = null
            } else {
                map.cameraPosition = CameraPosition.Builder()
                    .target(LatLng(0.0, 0.0))
                    .zoom(2.0)
                    .build()
            }
        }
    }

    private fun configureUiSettings(map: MapLibreMap) {
        map.uiSettings.apply {
            // Requirement 5: Show compass on rotation and fade when facing north; tapping resets to North-Up
            isCompassEnabled = true
            setCompassFadeFacingNorth(true)
            setCompassGravity(Gravity.TOP or Gravity.START)
            setCompassMargins(dp(12), dp(12), 0, 0)
            // Gestures
            isRotateGesturesEnabled = true
            isTiltGesturesEnabled = true
            isZoomGesturesEnabled = true
            isScrollGesturesEnabled = true
            isAttributionEnabled = true
            isLogoEnabled = false
        }
    }

    fun checkPreferences() {
        val settings = Application.prefs
        if (modeProvider() == MapConstants.MODE_MAP) {
            rotateWithCompass = settings.getBoolean(
                context.getString(R.string.pref_key_rotate_map_with_compass),
                true
            )
        } else {
            rotateWithCompass = false
        }
        updateMyLocationButtonTheme()
        loadStyleIfNeeded(force = false)
    }

    private fun updateMyLocationButtonTheme() {
        val dark = PreferenceUtil.darkTheme(Application.app, Application.prefs)
        myLocationButton?.let { card ->
            card.setCardBackgroundColor(if (dark) Color.parseColor("#E6262626") else Color.parseColor("#E6FFFFFF"))
            (card.getChildAt(0) as? ImageButton)?.imageTintList =
                ColorStateList.valueOf(if (dark) Color.WHITE else Color.parseColor("#616161"))
        }
    }

    private fun loadStyleIfNeeded(force: Boolean) {
        val map = mapLibreMap ?: return
        val useDark = PreferenceUtil.darkTheme(Application.app, Application.prefs)
        val mode = modeProvider()
        if (!force && useDark == currentDarkTheme && mode == currentStyleMode && map.style != null) {
            return
        }
        currentDarkTheme = useDark
        currentStyleMode = mode

        // Requirement 7, 8 & 15: HD CARTO vector tiles following dark mode with 1.85x scaled landmark/street labels
        val styleUrl = if (useDark) STYLE_URL_DARK else STYLE_URL_LIGHT
        val bgColor = if (useDark) Color.parseColor("#121212") else Color.parseColor("#F5F5F5")
        rootView.setBackgroundColor(bgColor)
        mapView.setBackgroundColor(bgColor)
        if (useDark) {
            styleReadyForReveal = false
            loadingCover?.apply {
                animate().cancel()
                alpha = 1f
                setBackgroundColor(bgColor)
                visibility = View.VISIBLE
            }
            // Safety fallback so cover never stays stuck if offline
            mainHandler.postDelayed({ revealMapSmoothly() }, 3500L)
        }
        val onStyleLoaded = Style.OnStyleLoaded { style ->
            if (mode == MapConstants.MODE_ACCURACY) {
                addHdSatelliteOverlay(style)
            }
            ensureOverlayLayers(style)
            refreshAllOverlays(style)
            styleReadyForReveal = true
        }
        styleExecutor.execute {
            val scaledJson = fetchAndScaleStyleJson(styleUrl, LABEL_SCALE_FACTOR, useDark)
            mainHandler.post {
                val activeMap = mapLibreMap ?: return@post
                if (scaledJson != null) {
                    activeMap.setStyle(Style.Builder().fromJson(scaledJson), onStyleLoaded)
                } else {
                    activeMap.setStyle(Style.Builder().fromUri(styleUrl), onStyleLoaded)
                }
            }
        }
    }

    private fun fetchAndScaleStyleJson(styleUrl: String, scale: Double, useDark: Boolean): String? {
        return try {
            val conn = (URL(styleUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                requestMethod = "GET"
            }
            val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            conn.disconnect()

            val root = JSONObject(raw)
            val layers = root.optJSONArray("layers") ?: return raw
            for (i in 0 until layers.length()) {
                val layer = layers.optJSONObject(i) ?: continue
                if (layer.optString("type") != "symbol") continue

                val layout = layer.optJSONObject("layout") ?: JSONObject().also { layer.put("layout", it) }
                if (layout.has("text-size")) {
                    val ts = layout.get("text-size")
                    layout.put("text-size", scaleTextSizeValue(ts, scale))
                } else {
                    layout.put("text-size", 14.0 * scale)
                }
                if (useDark) {
                    val paint = layer.optJSONObject("paint") ?: JSONObject().also { layer.put("paint", it) }
                    if (!paint.has("text-halo-width")) {
                        paint.put("text-halo-width", 1.5)
                    }
                }
            }
            root.toString()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch/scale style JSON, falling back to URI: $e")
            null
        }
    }

    private fun scaleTextSizeValue(value: Any, scale: Double): Any {
        return when (value) {
            is Number -> maxOf(14.0, value.toDouble() * scale)
            is JSONObject -> {
                val stops = value.optJSONArray("stops")
                if (stops != null) {
                    val newStops = JSONArray()
                    for (i in 0 until stops.length()) {
                        val pair = stops.optJSONArray(i)
                        if (pair != null && pair.length() >= 2) {
                            val newPair = JSONArray()
                            newPair.put(pair.get(0))
                            val outVal = pair.get(1)
                            if (outVal is Number) {
                                newPair.put(maxOf(14.0, outVal.toDouble() * scale))
                            } else {
                                newPair.put(outVal)
                            }
                            newStops.put(newPair)
                        }
                    }
                    value.put("stops", newStops)
                }
                value
            }
            is JSONArray -> {
                // Handle ["interpolate", ["linear"], ["zoom"], z1, s1, z2, s2, ...] or ["step", ["zoom"], s0, z1, s1, ...]
                val op = value.optString(0)
                if (op == "interpolate" && value.length() >= 5) {
                    val out = JSONArray()
                    for (i in 0 until value.length()) {
                        val elem = value.get(i)
                        if (i >= 4 && i % 2 == 0 && elem is Number) {
                            out.put(maxOf(14.0, elem.toDouble() * scale))
                        } else {
                            out.put(elem)
                        }
                    }
                    out
                } else if (op == "step" && value.length() >= 3) {
                    val out = JSONArray()
                    for (i in 0 until value.length()) {
                        val elem = value.get(i)
                        if (i >= 2 && i % 2 == 0 && elem is Number) {
                            out.put(maxOf(14.0, elem.toDouble() * scale))
                        } else {
                            out.put(elem)
                        }
                    }
                    out
                } else {
                    value
                }
            }
            else -> value
        }
    }

    private fun revealMapSmoothly() {
        val cover = loadingCover ?: return
        if (cover.visibility != View.VISIBLE) return
        cover.animate()
            .alpha(0f)
            .setDuration(150L)
            .withEndAction {
                cover.visibility = View.GONE
                cover.alpha = 1f
            }
            .start()
    }

    private fun addHdSatelliteOverlay(style: Style) {
        try {
            val tileUrl = "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}"
            val tileSet = TileSet("2.2.0", tileUrl).apply {
                minZoom = 1f
                maxZoom = 19f
                attribution = "Tiles © Esri"
            }
            val rasterSource = RasterSource(SOURCE_SATELLITE, tileSet, 256)
            style.addSource(rasterSource)
            val rasterLayer = RasterLayer(LAYER_SATELLITE, SOURCE_SATELLITE)
            style.addLayer(rasterLayer)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add HD satellite overlay: $e")
        }
    }

    private fun ensureOverlayLayers(style: Style) {
        if (style.getSource(SOURCE_ACCURACY) == null) {
            style.addSource(GeoJsonSource(SOURCE_ACCURACY))
        }
        if (style.getSource(SOURCE_PATH_LINES) == null) {
            style.addSource(GeoJsonSource(SOURCE_PATH_LINES))
        }
        if (style.getSource(SOURCE_ERROR_LINE) == null) {
            style.addSource(GeoJsonSource(SOURCE_ERROR_LINE))
        }
        if (style.getSource(SOURCE_MY_LOCATION) == null) {
            style.addSource(GeoJsonSource(SOURCE_MY_LOCATION))
        }
        if (style.getSource(SOURCE_GROUND_TRUTH) == null) {
            style.addSource(GeoJsonSource(SOURCE_GROUND_TRUTH))
        }

        if (style.getLayer(LAYER_ACCURACY_FILL) == null) {
            style.addLayer(
                FillLayer(LAYER_ACCURACY_FILL, SOURCE_ACCURACY).withProperties(
                    PropertyFactory.fillColor(Color.parseColor("#332196F3")),
                    PropertyFactory.fillOutlineColor(Color.parseColor("#882196F3"))
                )
            )
        }
        if (style.getLayer(LAYER_PATH_LINES) == null) {
            style.addLayer(
                LineLayer(LAYER_PATH_LINES, SOURCE_PATH_LINES).withProperties(
                    PropertyFactory.lineColor(Color.RED),
                    PropertyFactory.lineWidth(2.5f)
                )
            )
        }
        if (style.getLayer(LAYER_ERROR_LINE) == null) {
            style.addLayer(
                LineLayer(LAYER_ERROR_LINE, SOURCE_ERROR_LINE).withProperties(
                    PropertyFactory.lineColor(Color.WHITE),
                    PropertyFactory.lineWidth(2.5f)
                )
            )
        }
        if (style.getLayer(LAYER_MY_LOCATION_HALO) == null) {
            style.addLayer(
                CircleLayer(LAYER_MY_LOCATION_HALO, SOURCE_MY_LOCATION).withProperties(
                    PropertyFactory.circleRadius(8.5f),
                    PropertyFactory.circleColor(Color.WHITE),
                    PropertyFactory.circleStrokeWidth(1.5f),
                    PropertyFactory.circleStrokeColor(Color.parseColor("#44000000"))
                )
            )
        }
        if (style.getLayer(LAYER_MY_LOCATION_DOT) == null) {
            style.addLayer(
                CircleLayer(LAYER_MY_LOCATION_DOT, SOURCE_MY_LOCATION).withProperties(
                    PropertyFactory.circleRadius(6.0f),
                    PropertyFactory.circleColor(Color.parseColor("#4285F4"))
                )
            )
        }
        if (style.getLayer(LAYER_GROUND_TRUTH) == null) {
            style.addLayer(
                CircleLayer(LAYER_GROUND_TRUTH, SOURCE_GROUND_TRUTH).withProperties(
                    PropertyFactory.circleRadius(7.5f),
                    PropertyFactory.circleColor(Color.parseColor("#E53935")),
                    PropertyFactory.circleStrokeWidth(2.0f),
                    PropertyFactory.circleStrokeColor(Color.WHITE)
                )
            )
        }
    }

    private fun refreshAllOverlays(style: Style) {
        lastLocation?.let { updateLocationOverlay(style, it) }
        groundTruthLocation?.let { updateGroundTruthOverlay(style, it) }
        updateErrorLineOverlay(style)
        updatePathLinesOverlay(style)
    }

    fun onLocationChanged(loc: Location) {
        val map = mapLibreMap
        val latLng = LatLng(loc.latitude, loc.longitude)
        if (map != null && !gotFix) {
            map.cameraPosition = CameraPosition.Builder()
                .target(latLng)
                .zoom(MapConstants.CAMERA_INITIAL_ZOOM.toDouble())
                .bearing(MapConstants.CAMERA_INITIAL_BEARING.toDouble())
                .build()
            gotFix = true
        }

        val mode = modeProvider()
        if (mode == MapConstants.MODE_ACCURACY && lastLocation != null) {
            if (drawPathLine(lastLocation!!, loc)) {
                lastLocation = loc
            }
        }
        if (mode == MapConstants.MODE_ACCURACY && !allowGroundTruthChangeProvider()) {
            val gt = groundTruthLocationProvider() ?: groundTruthLocation
            if (gt != null) {
                currentErrorLinePoints = listOf(
                    Point.fromLngLat(gt.longitude, gt.latitude),
                    Point.fromLngLat(loc.longitude, loc.latitude)
                )
            }
        }
        lastLocation = loc

        map?.getStyle { style ->
            ensureOverlayLayers(style)
            updateLocationOverlay(style, loc)
            updateErrorLineOverlay(style)
        }
    }

    fun onOrientationChanged(orientation: Double) {
        val map = mapLibreMap ?: return
        if (modeProvider() != MapConstants.MODE_MAP || !rotateWithCompass || lastLocation == null) {
            return
        }
        if (System.currentTimeMillis() - lastMapTouchTime > MapConstants.MOVE_MAP_INTERACTION_THRESHOLD) {
            val current = map.cameraPosition
            val target = lastLocation?.let { LatLng(it.latitude, it.longitude) } ?: current.target
            map.moveCamera(
                CameraUpdateFactory.newCameraPosition(
                    CameraPosition.Builder(current)
                        .target(target)
                        .bearing(orientation)
                        .build()
                )
            )
        }
    }

    fun addGroundTruthMarker(location: Location) {
        groundTruthLocation = location
        mapLibreMap?.getStyle { style ->
            ensureOverlayLayers(style)
            updateGroundTruthOverlay(style, location)
        }
    }

    fun removeGroundTruthMarker() {
        groundTruthLocation = null
        currentErrorLinePoints = null
        mapLibreMap?.getStyle { style ->
            style.getSourceAs<GeoJsonSource>(SOURCE_GROUND_TRUTH)
                ?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
            updateErrorLineOverlay(style)
        }
    }

    fun drawPathLine(loc1: Location, loc2: Location): Boolean {
        if (loc1.distanceTo(loc2) < MapConstants.DRAW_LINE_THRESHOLD_METERS) {
            return false
        }
        pathSegments.add(
            listOf(
                Point.fromLngLat(loc1.longitude, loc1.latitude),
                Point.fromLngLat(loc2.longitude, loc2.latitude)
            )
        )
        mapLibreMap?.getStyle { style ->
            ensureOverlayLayers(style)
            updatePathLinesOverlay(style)
        }
        return true
    }

    fun removePathLines() {
        pathSegments.clear()
        currentErrorLinePoints = null
        mapLibreMap?.getStyle { style ->
            updatePathLinesOverlay(style)
            updateErrorLineOverlay(style)
        }
    }

    fun resetFix() {
        gotFix = false
    }

    fun getCameraPosition(): Triple<Double, Double, Double>? {
        val pos = mapLibreMap?.cameraPosition ?: return null
        val target = pos.target ?: return null
        return Triple(target.latitude, target.longitude, pos.zoom)
    }

    fun setCameraPosition(lat: Double, lon: Double, zoom: Double) {
        val map = mapLibreMap
        if (map != null) {
            map.cameraPosition = CameraPosition.Builder()
                .target(LatLng(lat, lon))
                .zoom(zoom)
                .build()
            gotFix = true
        } else {
            pendingCameraLatLng = LatLng(lat, lon)
            pendingCameraZoom = zoom
            gotFix = true
        }
    }

    private fun updateLocationOverlay(style: Style, loc: Location) {
        val point = Point.fromLngLat(loc.longitude, loc.latitude)
        style.getSourceAs<GeoJsonSource>(SOURCE_MY_LOCATION)?.setGeoJson(point)
        if (loc.hasAccuracy() && loc.accuracy > 0f) {
            val circle = createCirclePolygon(loc.latitude, loc.longitude, loc.accuracy.toDouble())
            style.getSourceAs<GeoJsonSource>(SOURCE_ACCURACY)?.setGeoJson(circle)
        }
    }

    private fun updateGroundTruthOverlay(style: Style, loc: Location) {
        val point = Point.fromLngLat(loc.longitude, loc.latitude)
        style.getSourceAs<GeoJsonSource>(SOURCE_GROUND_TRUTH)?.setGeoJson(point)
    }

    private fun updateErrorLineOverlay(style: Style) {
        val pts = currentErrorLinePoints
        val source = style.getSourceAs<GeoJsonSource>(SOURCE_ERROR_LINE) ?: return
        if (pts != null && pts.size >= 2) {
            source.setGeoJson(LineString.fromLngLats(pts))
        } else {
            source.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
        }
    }

    private fun updatePathLinesOverlay(style: Style) {
        val source = style.getSourceAs<GeoJsonSource>(SOURCE_PATH_LINES) ?: return
        val features = pathSegments.map { Feature.fromGeometry(LineString.fromLngLats(it)) }
        source.setGeoJson(FeatureCollection.fromFeatures(features))
    }

    private fun createCirclePolygon(latDeg: Double, lonDeg: Double, radiusMeters: Double, steps: Int = 48): Polygon {
        val earthRadius = 6378137.0
        val latRad = Math.toRadians(latDeg)
        val lonRad = Math.toRadians(lonDeg)
        val angularDist = radiusMeters / earthRadius
        val ring = ArrayList<Point>(steps + 1)
        for (i in 0..steps) {
            val bearing = 2.0 * Math.PI * i / steps
            val pLat = asin(
                sin(latRad) * cos(angularDist) +
                    cos(latRad) * sin(angularDist) * cos(bearing)
            )
            val pLon = lonRad + atan2(
                sin(bearing) * sin(angularDist) * cos(latRad),
                cos(angularDist) - sin(latRad) * sin(pLat)
            )
            ring.add(Point.fromLngLat(Math.toDegrees(pLon), Math.toDegrees(pLat)))
        }
        return Polygon.fromLngLats(listOf(ring))
    }

    fun onStart() {
        if (!isStarted) {
            mapView.onStart()
            isStarted = true
        }
    }

    fun onResume() {
        checkPreferences()
        if (!isResumed) {
            mapView.onResume()
            isResumed = true
        }
    }

    fun onPause() {
        if (isResumed) {
            mapView.onPause()
            isResumed = false
        }
    }

    fun onStop() {
        if (isStarted) {
            mapView.onStop()
            isStarted = false
        }
    }

    fun onSaveInstanceState(outState: Bundle) {
        mapView.onSaveInstanceState(outState)
    }

    fun onLowMemory() {
        mapView.onLowMemory()
    }

    fun onDestroy() {
        mapView.onDestroy()
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        private const val TAG = "OsmVectorMapView"
        private const val LABEL_SCALE_FACTOR = 1.85
        private val styleExecutor = Executors.newSingleThreadExecutor()
        private const val STYLE_URL_LIGHT = "https://basemaps.cartocdn.com/gl/voyager-gl-style/style.json"
        private const val STYLE_URL_DARK = "https://basemaps.cartocdn.com/gl/dark-matter-gl-style/style.json"
        private const val MAPTILER_KEY_BASE64 = "amdXY2VockFndXc2R1R1U3dQTmk="

        private const val SOURCE_SATELLITE = "gpstest-satellite-source"
        private const val LAYER_SATELLITE = "gpstest-satellite-layer"
        private const val SOURCE_ACCURACY = "gpstest-accuracy-source"
        private const val LAYER_ACCURACY_FILL = "gpstest-accuracy-fill"
        private const val SOURCE_PATH_LINES = "gpstest-path-source"
        private const val LAYER_PATH_LINES = "gpstest-path-layer"
        private const val SOURCE_ERROR_LINE = "gpstest-error-source"
        private const val LAYER_ERROR_LINE = "gpstest-error-layer"
        private const val SOURCE_MY_LOCATION = "gpstest-my-location-source"
        private const val LAYER_MY_LOCATION_HALO = "gpstest-my-location-halo"
        private const val LAYER_MY_LOCATION_DOT = "gpstest-my-location-dot"
        private const val SOURCE_GROUND_TRUTH = "gpstest-ground-truth-source"
        private const val LAYER_GROUND_TRUTH = "gpstest-ground-truth-layer"
    }
}
