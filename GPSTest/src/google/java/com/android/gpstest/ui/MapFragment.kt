/*
 * Copyright (C) 2008-2013 The Android Open Source Project,
 * Sean J. Barbeau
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
package com.android.gpstest.ui

import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.location.Location
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.coroutineScope
import androidx.lifecycle.flowWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.android.gpstest.Application
import com.android.gpstest.Application.Companion.prefs
import com.android.gpstest.R
import com.android.gpstest.library.data.LocationRepository
import com.android.gpstest.library.util.MathUtils
import com.android.gpstest.library.util.PreferenceUtil
import com.android.gpstest.map.MapConstants
import com.android.gpstest.map.MapViewModelController
import com.android.gpstest.map.MapViewModelController.MapInterface
import com.android.gpstest.map.OnMapClickListener
import com.android.gpstest.map.OsmVectorMapView
import com.android.gpstest.util.CoordinateTransformUtils
import com.android.gpstest.util.MapUtils
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.GoogleMapOptions
import com.google.android.gms.maps.GoogleMap.OnCameraChangeListener
import com.google.android.gms.maps.GoogleMap.OnMapLongClickListener
import com.google.android.gms.maps.GoogleMap.OnMyLocationButtonClickListener
import com.google.android.gms.maps.LocationSource
import com.google.android.gms.maps.LocationSource.OnLocationChangedListener
import com.google.android.gms.maps.SupportMapFragment
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.MapStyleOptions
import com.google.android.gms.maps.model.Marker
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.Polyline
import com.google.android.gms.maps.model.PolylineOptions
import com.google.android.material.card.MaterialCardView
import com.google.maps.android.SphericalUtil
import com.google.maps.android.ktx.awaitMap
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import javax.inject.Inject

@AndroidEntryPoint
class MapFragment : SupportMapFragment(), View.OnClickListener, LocationSource,
    OnCameraChangeListener, GoogleMap.OnMapClickListener, OnMapLongClickListener,
    OnMyLocationButtonClickListener, MapInterface {
    private var savedInstanceState: Bundle? = null
    private var map: GoogleMap? = null
    private var latLng: LatLng? = null
    private var listener: OnLocationChangedListener? = null

    // Camera control
    private var lastMapTouchTime: Long = 0
    private var lastCameraPosition: CameraPosition? = null
    private var gotFix = false

    // User preferences for map rotation and tilt based on sensors
    private var rotate = false
    private var tiltEnabled = false
    private var onMapClickListener: OnMapClickListener? = null
    private var groundTruthMarker: Marker? = null
    private var errorLine: Polyline? = null
    private var lastLocation: Location? = null
    private var latestRawLocation: Location? = null
    private var pathLines: MutableList<Polyline> = ArrayList()
    private var rawPathSegments: MutableList<Pair<Location, Location>> = ArrayList()
    private var gcj02CorrectionEnabled: Boolean = true
    var mapController: MapViewModelController? = null

    // Requirement 9: OSM toggle state and embedded HD MapLibre OSM view
    private var useOsmLayer: Boolean = false
    private var googleMapView: View? = null
    private var osmContainer: FrameLayout? = null
    private var osmMap: OsmVectorMapView? = null
    private var layerToggleCard: MaterialCardView? = null
    private var googleMapCover: View? = null

    @Inject
    lateinit var repository: LocationRepository

    private var locationFlow: Job? = null
    private var sensorFlow: Job? = null

    private val trackingListener: SharedPreferences.OnSharedPreferenceChangeListener =
        PreferenceUtil.newStopTrackingListener({ onGnssStopped() }, prefs)

    override fun onCreate(savedInstanceState: Bundle?) {
        if (PreferenceUtil.darkTheme(Application.app, prefs)) {
            val args = arguments ?: Bundle()
            if (!args.containsKey("MapOptions")) {
                args.putParcelable(
                    "MapOptions",
                    GoogleMapOptions().backgroundColor(Color.parseColor("#121212"))
                )
                arguments = args
            }
        }
        super.onCreate(savedInstanceState)
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val gMapView = super.onCreateView(inflater, container, savedInstanceState)
        googleMapView = gMapView

        lastLocation = null
        latestRawLocation = null
        this.savedInstanceState = savedInstanceState
        useOsmLayer = isOsmSelectedInPrefs()
        gcj02CorrectionEnabled = isGcj02CorrectionEnabledInPrefs()

        Application.prefs.registerOnSharedPreferenceChangeListener(trackingListener)

        mapController = MapViewModelController(activity, this)

        // Wrap Google Map view + dark loading cover + OSM container + Layer Toggle Button in a FrameLayout
        val initialDark = PreferenceUtil.darkTheme(Application.app, prefs)
        val darkBg = Color.parseColor("#121212")
        val wrapper = FrameLayout(requireContext()).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            if (initialDark) setBackgroundColor(darkBg)
        }
        if (gMapView != null) {
            if (initialDark) gMapView.setBackgroundColor(darkBg)
            wrapper.addView(
                gMapView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        val cover = View(requireContext()).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(darkBg)
            elevation = dp(2).toFloat()
            visibility = if (initialDark && !useOsmLayer) View.VISIBLE else View.GONE
        }
        googleMapCover = cover
        wrapper.addView(cover)
        if (initialDark && !useOsmLayer) {
            cover.postDelayed({ revealGoogleMapCover() }, 3500L)
        }

        val osmHolder = FrameLayout(requireContext()).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            visibility = if (useOsmLayer) View.VISIBLE else View.GONE
        }
        osmContainer = osmHolder
        wrapper.addView(osmHolder)

        addLayerToggleButton(wrapper)

        if (useOsmLayer) {
            ensureOsmMapInitialized()
            gMapView?.visibility = View.GONE
        }

        if (isGooglePlayServicesInstalled) {
            val mapFragment = this
            lifecycle.coroutineScope.launchWhenCreated {
                val googleMap = awaitMap()
                setupMap(mapFragment, googleMap)
                observeLocationUpdateStates()
            }
        } else {
            if (!useOsmLayer) {
                val sp = Application.prefs
                if (!sp.getBoolean(MapConstants.PREFERENCE_SHOWED_DIALOG, false)) {
                    val builder = AlertDialog.Builder(requireActivity())
                    builder.setMessage(getString(R.string.please_install_google_maps))
                    builder.setPositiveButton(getString(R.string.install)) { _, _ ->
                        sp.edit().putBoolean(MapConstants.PREFERENCE_SHOWED_DIALOG, true).apply()
                        val intent = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("market://details?id=com.google.android.apps.maps")
                        )
                        startActivity(intent)
                    }
                    builder.setNegativeButton(getString(R.string.no_thanks)) { _, _ ->
                        sp.edit().putBoolean(MapConstants.PREFERENCE_SHOWED_DIALOG, true).apply()
                    }
                    builder.create().show()
                }
            }
            @Suppress("OPT_IN_USAGE")
            observeLocationUpdateStates()
        }

        return wrapper
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun addLayerToggleButton(parent: FrameLayout) {
        val dark = PreferenceUtil.darkTheme(Application.app, prefs)
        val card = MaterialCardView(requireContext()).apply {
            radius = dp(4).toFloat()
            cardElevation = dp(6).toFloat()
            setCardBackgroundColor(if (dark) Color.parseColor("#E6262626") else Color.parseColor("#E6FFFFFF"))
            val lp = FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.END)
            // Position cleanly below the My Location button (top=12dp + 40dp + 12dp spacing = 64dp)
            lp.setMargins(0, dp(64), dp(12), 0)
            layoutParams = lp
        }
        val btn = ImageButton(requireContext()).apply {
            setImageResource(R.drawable.ic_layers_24)
            imageTintList = ColorStateList.valueOf(
                if (useOsmLayer) Color.parseColor("#4285F4")
                else if (dark) Color.WHITE else Color.parseColor("#616161")
            )
            background = null
            contentDescription = "Switch map layer (Google Maps / OSM)"
            setOnClickListener { showLayerSelectionDialog() }
        }
        card.addView(
            btn,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        parent.addView(card)
        layerToggleCard = card
    }

    private fun updateLayerToggleButtonStyle() {
        val dark = PreferenceUtil.darkTheme(Application.app, prefs)
        layerToggleCard?.let { card ->
            card.setCardBackgroundColor(if (dark) Color.parseColor("#E6262626") else Color.parseColor("#E6FFFFFF"))
            (card.getChildAt(0) as? ImageButton)?.imageTintList = ColorStateList.valueOf(
                if (useOsmLayer) Color.parseColor("#4285F4")
                else if (dark) Color.WHITE else Color.parseColor("#616161")
            )
        }
    }

    private fun ensureOsmMapInitialized() {
        if (osmMap != null || osmContainer == null) {
            return
        }
        val controller = OsmVectorMapView(
            context = requireContext(),
            modeProvider = { mapController?.mode ?: MapConstants.MODE_MAP },
            allowGroundTruthChangeProvider = { mapController?.allowGroundTruthChange() ?: false },
            groundTruthLocationProvider = { mapController?.groundTruthLocation },
            onMapTapLocation = { loc ->
                lastMapTouchTime = System.currentTimeMillis()
                addGroundTruthMarker(loc)
                onMapClickListener?.onMapClick(loc)
            }
        )
        osmMap = controller
        osmContainer!!.addView(controller.rootView)
        controller.onCreate(null)
        if (isStartedOrResumed()) {
            controller.onStart()
        }
        if (isResumed) {
            controller.onResume()
        }
        lastLocation?.let { controller.onLocationChanged(it) }
        mapController?.groundTruthLocation?.let { controller.addGroundTruthMarker(it) }
    }

    private fun isStartedOrResumed(): Boolean =
        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    private fun isGcj02CorrectionEnabledInPrefs(): Boolean {
        return prefs.getBoolean(getString(R.string.pref_key_china_gcj02_correction), true)
    }

    private fun toGoogleLatLng(lat: Double, lon: Double): LatLng {
        return if (gcj02CorrectionEnabled) {
            val (gLat, gLon) = CoordinateTransformUtils.wgs84ToGcj02(lat, lon)
            LatLng(gLat, gLon)
        } else {
            LatLng(lat, lon)
        }
    }

    private fun toGoogleLatLng(loc: Location): LatLng =
        toGoogleLatLng(loc.latitude, loc.longitude)

    private fun toGoogleLocation(loc: Location): Location {
        return if (gcj02CorrectionEnabled) {
            CoordinateTransformUtils.wgs84ToGcj02Location(loc)
        } else {
            loc
        }
    }

    private fun fromGoogleLatLngToWgs84(latLng: LatLng): Location {
        val (wLat, wLon) = if (gcj02CorrectionEnabled) {
            CoordinateTransformUtils.gcj02ToWgs84(latLng.latitude, latLng.longitude)
        } else {
            Pair(latLng.latitude, latLng.longitude)
        }
        return Location("OnMapClick").apply {
            latitude = wLat
            longitude = wLon
        }
    }

    private fun refreshGoogleMapOverlaysForCoordinateMode() {
        val googleMap = map ?: return
        val currentLoc = latestRawLocation ?: lastLocation
        if (currentLoc != null) {
            val displayLoc = toGoogleLocation(currentLoc)
            listener?.onLocationChanged(displayLoc)
            val displayLatLng = LatLng(displayLoc.latitude, displayLoc.longitude)
            this.latLng = displayLatLng
            if (!useOsmLayer) {
                val zoom = googleMap.cameraPosition.zoom
                googleMap.moveCamera(CameraUpdateFactory.newLatLngZoom(displayLatLng, zoom))
            }
        }
        val gtLoc = mapController?.groundTruthLocation
        if (gtLoc != null) {
            val gtLatLng = toGoogleLatLng(gtLoc)
            if (groundTruthMarker != null) {
                groundTruthMarker!!.position = gtLatLng
            }
            if (errorLine != null && currentLoc != null) {
                errorLine!!.points = listOf(gtLatLng, toGoogleLatLng(currentLoc))
            }
        }
        if (rawPathSegments.isNotEmpty()) {
            for (line in pathLines) {
                line.remove()
            }
            pathLines = ArrayList()
            for ((loc1, loc2) in rawPathSegments) {
                val line = googleMap.addPolyline(
                    PolylineOptions()
                        .add(toGoogleLatLng(loc1), toGoogleLatLng(loc2))
                        .color(Color.RED)
                        .width(2.0f)
                        .geodesic(true)
                )
                pathLines.add(line)
            }
        }
    }

    private fun getSavedMapTypeValue(): String {
        return prefs.getString(
            getString(R.string.pref_key_map_type),
            GoogleMap.MAP_TYPE_NORMAL.toString()
        ) ?: GoogleMap.MAP_TYPE_NORMAL.toString()
    }

    private fun isOsmSelectedInPrefs(): Boolean {
        return getSavedMapTypeValue() == MAP_TYPE_OSM_VALUE
    }

    private fun showLayerSelectionDialog() {
        val ctx = context ?: return
        val entries = resources.getStringArray(R.array.map_type_entries)
        val values = resources.getStringArray(R.array.map_type_values)
        val currentValue = getSavedMapTypeValue()
        val checkedIndex = values.indexOf(currentValue).coerceAtLeast(0)

        AlertDialog.Builder(ctx)
            .setTitle(R.string.pref_map_type_title)
            .setSingleChoiceItems(entries, checkedIndex) { dialog, which ->
                if (which in values.indices) {
                    val selectedValue = values[which]
                    prefs.edit().putString(getString(R.string.pref_key_map_type), selectedValue).apply()
                    applySelectedMapType(selectedValue, showToast = true, label = entries[which])
                }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun applySelectedMapType(selectedValue: String, showToast: Boolean = false, label: String? = null) {
        val wantOsm = (selectedValue == MAP_TYPE_OSM_VALUE)
        if (wantOsm != useOsmLayer) {
            useOsmLayer = wantOsm
            if (useOsmLayer) {
                ensureOsmMapInitialized()
                map?.cameraPosition?.let { pos ->
                    val wgsCenter = fromGoogleLatLngToWgs84(pos.target)
                    osmMap?.setCameraPosition(wgsCenter.latitude, wgsCenter.longitude, pos.zoom.toDouble())
                }
                googleMapView?.visibility = View.GONE
                osmContainer?.visibility = View.VISIBLE
                osmMap?.onStart()
                osmMap?.onResume()
            } else {
                osmMap?.getCameraPosition()?.let { (lat, lon, zoom) ->
                    map?.moveCamera(CameraUpdateFactory.newLatLngZoom(toGoogleLatLng(lat, lon), zoom.toFloat()))
                }
                osmMap?.onPause()
                osmContainer?.visibility = View.GONE
                googleMapView?.visibility = View.VISIBLE
            }
        }
        if (!useOsmLayer && map != null && mapController?.mode == MapConstants.MODE_MAP) {
            val googleType = selectedValue.toIntOrNull() ?: GoogleMap.MAP_TYPE_NORMAL
            if (map!!.mapType != googleType) {
                map!!.mapType = googleType
            }
        }
        updateLayerToggleButtonStyle()
        if (showToast && label != null && context != null) {
            Toast.makeText(requireContext(), label, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStart() {
        super.onStart()
        if (useOsmLayer) {
            osmMap?.onStart()
        }
    }

    override fun onSaveInstanceState(bundle: Bundle) {
        mapController?.let { mc ->
            bundle.putString(MapConstants.MODE, mc.mode)
            bundle.putBoolean(MapConstants.ALLOW_GROUND_TRUTH_CHANGE, mc.allowGroundTruthChange())
            if (mc.groundTruthLocation != null) {
                bundle.putParcelable(MapConstants.GROUND_TRUTH, mc.groundTruthLocation)
            }
        }
        osmMap?.onSaveInstanceState(bundle)
        super.onSaveInstanceState(bundle)
    }

    override fun onResume() {
        checkMapPreferences()
        updateLayerToggleButtonStyle()
        if (useOsmLayer) {
            osmMap?.onResume()
        }
        super.onResume()
    }

    override fun onPause() {
        osmMap?.onPause()
        super.onPause()
    }

    override fun onStop() {
        osmMap?.onStop()
        super.onStop()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        osmMap?.onLowMemory()
    }

    override fun onDestroyView() {
        Application.prefs.unregisterOnSharedPreferenceChangeListener(trackingListener)
        osmMap?.onDestroy()
        osmMap = null
        osmContainer = null
        googleMapView = null
        googleMapCover = null
        layerToggleCard = null
        super.onDestroyView()
    }

    override fun onClick(v: View) {}

    private fun setupMap(mapFragment: MapFragment, googleMap: GoogleMap) {
        map = googleMap
        mapController!!.restoreState(savedInstanceState, arguments, groundTruthMarker == null)
        checkMapPreferences()

        try {
            googleMap.isMyLocationEnabled = true
        } catch (e: SecurityException) {
            Log.e(mapController!!.mode, "Tried to initialize my location on Google Map - $e")
        }
        googleMap.setLocationSource(mapFragment)
        googleMap.setOnCameraChangeListener(mapFragment)
        googleMap.setOnMapClickListener(mapFragment)
        googleMap.setOnMapLongClickListener(mapFragment)
        googleMap.setOnMyLocationButtonClickListener(mapFragment)
        googleMap.uiSettings.isMapToolbarEnabled = false
        googleMap.uiSettings.isCompassEnabled = true
        googleMap.setOnMapLoadedCallback {
            googleMapCover?.postDelayed({ revealGoogleMapCover() }, 200L)
        }
    }

    private fun revealGoogleMapCover() {
        val cover = googleMapCover ?: return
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

    @ExperimentalCoroutinesApi
    private fun observeLocationUpdateStates() {
        repository.receivingLocationUpdates
            .flowWithLifecycle(lifecycle, Lifecycle.State.STARTED)
            .onEach {
                when (it) {
                    true -> onGnssStarted()
                    false -> onGnssStopped()
                }
            }
            .launchIn(lifecycleScope)
    }

    @ExperimentalCoroutinesApi
    private fun onGnssStarted() {
        gotFix = false
        osmMap?.resetFix()
        observeFlows()
    }

    private fun onGnssStopped() {
        cancelFlows()
    }

    private fun cancelFlows() {
        locationFlow?.cancel()
        sensorFlow?.cancel()
    }

    @ExperimentalCoroutinesApi
    private fun observeFlows() {
        observeLocationFlow()
        observeSensorFlow()
    }

    @ExperimentalCoroutinesApi
    private fun observeLocationFlow() {
        if (locationFlow?.isActive == true) {
            return
        }
        locationFlow = repository.getLocations()
            .flowWithLifecycle(lifecycle, Lifecycle.State.STARTED)
            .onEach {
                onLocationChanged(it)
            }
            .launchIn(lifecycleScope)
    }

    @ExperimentalCoroutinesApi
    private fun observeSensorFlow() {
        if (sensorFlow?.isActive == true) {
            return
        }
        sensorFlow = repository.getSensorUpdates()
            .flowWithLifecycle(lifecycle, Lifecycle.State.STARTED)
            .onEach {
                onOrientationChanged(it.values[0], it.values[1])
            }
            .launchIn(lifecycleScope)
    }

    private fun onLocationChanged(loc: Location) {
        latestRawLocation = loc
        // Always update embedded OSM view if initialized
        osmMap?.onLocationChanged(loc)

        // Update real-time location on Google Map (shifted to GCJ-02 in Mainland China if enabled)
        val displayLoc = toGoogleLocation(loc)
        listener?.onLocationChanged(displayLoc)

        val latLng = LatLng(displayLoc.latitude, displayLoc.longitude)
        this.latLng = latLng
        val googleMap = map
        if (googleMap != null) {
            val bounds = googleMap.projection.visibleRegion.latLngBounds
            if (!gotFix &&
                (!bounds.contains(latLng) ||
                        googleMap.cameraPosition.zoom < googleMap.maxZoomLevel / 2)
            ) {
                val tilt =
                    if (mapController!!.mode == MapConstants.MODE_MAP) MapConstants.CAMERA_INITIAL_TILT_MAP else MapConstants.CAMERA_INITIAL_TILT_ACCURACY
                val cameraPosition = CameraPosition.Builder()
                    .target(latLng)
                    .zoom(MapConstants.CAMERA_INITIAL_ZOOM)
                    .bearing(MapConstants.CAMERA_INITIAL_BEARING)
                    .tilt(tilt)
                    .build()
                googleMap.moveCamera(CameraUpdateFactory.newCameraPosition(cameraPosition))
            }
            gotFix = true
            if (mapController!!.mode == MapConstants.MODE_ACCURACY && !mapController!!.allowGroundTruthChange() && mapController!!.groundTruthLocation != null) {
                val gt = toGoogleLatLng(mapController!!.groundTruthLocation)
                val current = toGoogleLatLng(loc)
                if (errorLine == null) {
                    errorLine = googleMap.addPolyline(
                        PolylineOptions()
                            .add(gt, current)
                            .color(Color.WHITE)
                            .geodesic(true)
                    )
                } else {
                    errorLine!!.points = listOf(gt, current)
                }
            }
            if (mapController!!.mode == MapConstants.MODE_ACCURACY && lastLocation != null) {
                val drawn = drawPathLine(lastLocation!!, loc)
                if (drawn) {
                    lastLocation = loc
                }
            }
        }
        if (lastLocation == null) {
            lastLocation = loc
        }
    }

    private fun onOrientationChanged(orientation: Double, tilt: Double) {
        if (isHidden || !isResumed) {
            return
        }
        if (useOsmLayer) {
            osmMap?.onOrientationChanged(orientation)
            return
        }
        if (map == null || mapController!!.mode != MapConstants.MODE_MAP) {
            return
        }
        var mutableTilt = tilt

        if (latLng != null && rotate
            && (System.currentTimeMillis() - lastMapTouchTime
                    > MapConstants.MOVE_MAP_INTERACTION_THRESHOLD)
        ) {
            if (!tiltEnabled || java.lang.Double.isNaN(mutableTilt)) {
                mutableTilt =
                    if (lastCameraPosition != null) lastCameraPosition!!.tilt.toDouble() else 0.toDouble()
            }
            val clampedTilt = MathUtils.clamp(
                MapConstants.CAMERA_MIN_TILT.toDouble(),
                mutableTilt,
                MapConstants.CAMERA_MAX_TILT.toDouble()
            ).toFloat()
            val offset =
                MapConstants.TARGET_OFFSET_METERS * (clampedTilt / MapConstants.CAMERA_MAX_TILT)
            val cameraPosition = CameraPosition.builder().tilt(clampedTilt).bearing(
                orientation.toFloat()
            )
                .zoom((MapConstants.CAMERA_ANCHOR_ZOOM + mutableTilt / MapConstants.CAMERA_MAX_TILT).toFloat())
                .target(
                    if (tiltEnabled) SphericalUtil.computeOffset(
                        latLng!!,
                        offset,
                        orientation
                    ) else latLng!!
                ).build()
            map!!.moveCamera(CameraUpdateFactory.newCameraPosition(cameraPosition))
        }
    }

    override fun activate(listener: OnLocationChangedListener) {
        this.listener = listener
    }

    override fun deactivate() {
        listener = null
    }

    override fun onCameraChange(cameraPosition: CameraPosition) {
        if (System.currentTimeMillis() - lastMapTouchTime < MapConstants.MOVE_MAP_INTERACTION_THRESHOLD) {
            lastMapTouchTime = System.currentTimeMillis()
        }
        lastCameraPosition = cameraPosition
    }

    override fun onMapClick(latLng: LatLng) {
        lastMapTouchTime = System.currentTimeMillis()
        if (mapController!!.mode != MapConstants.MODE_ACCURACY || !mapController!!.allowGroundTruthChange()) {
            return
        }
        // Convert tapped Google Maps coordinate from GCJ-02 back to true WGS-84 in Mainland China
        val wgsLocation = fromGoogleLatLngToWgs84(latLng)
        if (map != null) {
            addGroundTruthMarker(wgsLocation)
        }
        onMapClickListener?.onMapClick(wgsLocation)
    }

    override fun addGroundTruthMarker(location: Location) {
        osmMap?.addGroundTruthMarker(location)
        if (map == null) {
            return
        }
        val latLng = toGoogleLatLng(location)
        if (groundTruthMarker == null) {
            groundTruthMarker = map!!.addMarker(
                MarkerOptions()
                    .position(latLng)
                    .title(Application.app.getString(R.string.ground_truth_marker_title))
            )
        } else {
            groundTruthMarker!!.position = latLng
        }
    }

    override fun removeGroundTruthMarker() {
        osmMap?.removeGroundTruthMarker()
        groundTruthMarker?.remove()
        groundTruthMarker = null
        errorLine?.remove()
        errorLine = null
    }

    override fun onMapLongClick(latLng: LatLng) {
        lastMapTouchTime = System.currentTimeMillis()
    }

    override fun onMyLocationButtonClick(): Boolean {
        lastMapTouchTime = System.currentTimeMillis()
        return false
    }

    fun setOnMapClickListener(listener: OnMapClickListener?) {
        onMapClickListener = listener
    }

    private fun checkMapPreferences() {
        val settings = Application.prefs
        val newGcj02 = isGcj02CorrectionEnabledInPrefs()
        val gcj02Changed = (newGcj02 != gcj02CorrectionEnabled)
        gcj02CorrectionEnabled = newGcj02
        if (gcj02Changed) {
            refreshGoogleMapOverlaysForCoordinateMode()
        }
        val savedMapType = getSavedMapTypeValue()
        if (mapController!!.mode == MapConstants.MODE_MAP) {
            applySelectedMapType(savedMapType, showToast = false)
        } else if (map != null && mapController!!.mode == MapConstants.MODE_ACCURACY) {
            applySelectedMapType(savedMapType, showToast = false)
            if (!useOsmLayer) {
                map!!.mapType = GoogleMap.MAP_TYPE_SATELLITE
            }
        }
        if (mapController!!.mode == MapConstants.MODE_MAP) {
            rotate = settings
                .getBoolean(getString(R.string.pref_key_rotate_map_with_compass), true)
            tiltEnabled = settings.getBoolean(getString(R.string.pref_key_tilt_map_with_sensors), true)
        }
        val useDarkTheme =
            Application.prefs.getBoolean(getString(R.string.pref_key_dark_theme), true)
        if (map != null && activity != null) {
            if (useDarkTheme) {
                map!!.setMapStyle(MapStyleOptions.loadRawResourceStyle(requireActivity(), R.raw.dark_theme))
            } else {
                map!!.setMapStyle(null)
            }
        }
    }

    override fun drawPathLine(loc1: Location, loc2: Location): Boolean {
        osmMap?.drawPathLine(loc1, loc2)
        if (loc1.distanceTo(loc2) < MapConstants.DRAW_LINE_THRESHOLD_METERS) {
            return false
        }
        if (map == null) {
            return false
        }
        rawPathSegments.add(Pair(Location(loc1), Location(loc2)))
        val line = map!!.addPolyline(
            PolylineOptions()
                .add(toGoogleLatLng(loc1), toGoogleLatLng(loc2))
                .color(Color.RED)
                .width(2.0f)
                .geodesic(true)
        )
        pathLines.add(line)
        return true
    }

    override fun removePathLines() {
        osmMap?.removePathLines()
        for (line in pathLines) {
            line.remove()
        }
        pathLines = ArrayList()
        rawPathSegments.clear()
    }

    companion object {
        private const val TAG = "GpsMapFragment"
        private const val MAP_TYPE_OSM_VALUE = "100"

        private val isGooglePlayServicesInstalled: Boolean
            get() = GoogleApiAvailability.getInstance()
                .isGooglePlayServicesAvailable(Application.app) == ConnectionResult.SUCCESS
    }
}