/*
 * Copyright (C) 2008-2026 The Android Open Source Project,
 * Sean J. Barbeau, GPSTest Contributors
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

import android.content.SharedPreferences
import android.location.Location
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.flowWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.android.gpstest.Application
import com.android.gpstest.library.data.LocationRepository
import com.android.gpstest.library.util.PreferenceUtil.newStopTrackingListener
import com.android.gpstest.map.MapConstants
import com.android.gpstest.map.MapViewModelController
import com.android.gpstest.map.MapViewModelController.MapInterface
import com.android.gpstest.map.OnMapClickListener
import com.android.gpstest.map.OsmVectorMapView
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import javax.inject.Inject

@AndroidEntryPoint
class MapFragment : Fragment(), MapInterface {
    private var osmMap: OsmVectorMapView? = null
    private var onMapClickListener: OnMapClickListener? = null
    var mapController: MapViewModelController? = null

    @Inject
    lateinit var repository: LocationRepository

    private var locationFlow: Job? = null
    private var sensorFlow: Job? = null

    private val trackingListener: SharedPreferences.OnSharedPreferenceChangeListener =
        newStopTrackingListener({ onGnssStopped() }, Application.prefs)

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        mapController = MapViewModelController(activity, this)

        val controller = OsmVectorMapView(
            context = requireContext(),
            modeProvider = { mapController?.mode ?: MapConstants.MODE_MAP },
            allowGroundTruthChangeProvider = { mapController?.allowGroundTruthChange() ?: false },
            groundTruthLocationProvider = { mapController?.groundTruthLocation },
            onMapTapLocation = { loc -> onMapClickListener?.onMapClick(loc) }
        )
        osmMap = controller
        controller.onCreate(savedInstanceState)

        mapController!!.restoreState(savedInstanceState, arguments, true)
        Application.prefs.registerOnSharedPreferenceChangeListener(trackingListener)

        observeLocationUpdateStates()
        return controller.rootView
    }

    override fun onStart() {
        super.onStart()
        osmMap?.onStart()
    }

    override fun onResume() {
        super.onResume()
        osmMap?.onResume()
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
        super.onDestroyView()
    }

    fun setOnMapClickListener(listener: OnMapClickListener?) {
        onMapClickListener = listener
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

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun onGnssStarted() {
        osmMap?.resetFix()
        observeFlows()
    }

    private fun onGnssStopped() {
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
            .onEach { loc ->
                osmMap?.onLocationChanged(loc)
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
            .onEach { sensor ->
                if (!isHidden && isResumed) {
                    osmMap?.onOrientationChanged(sensor.values[0])
                }
            }
            .launchIn(lifecycleScope)
    }

    override fun addGroundTruthMarker(location: Location) {
        osmMap?.addGroundTruthMarker(location)
    }

    override fun removeGroundTruthMarker() {
        osmMap?.removeGroundTruthMarker()
    }

    override fun drawPathLine(loc1: Location, loc2: Location): Boolean {
        return osmMap?.drawPathLine(loc1, loc2) ?: false
    }

    override fun removePathLines() {
        osmMap?.removePathLines()
    }

    companion object {
        private const val TAG = "GpsMapFragment"
    }
}