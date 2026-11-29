/*
 * Copyright (C) 2014-2018 University of South Florida (sjbarbeau@gmail.com), Sean J. Barbeau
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
package com.android.gpstest.util;

import android.location.Location;

import org.maplibre.android.geometry.LatLng;

public class MapUtils {

    public static LatLng makeLatLng(double lat, double lon) {
        return new LatLng(lat, lon);
    }

    public static LatLng makeLatLng(Location l) {
        return makeLatLng(l.getLatitude(), l.getLongitude());
    }

    public static Location makeLocation(LatLng latLng) {
        Location l = new Location("FromLatLng");
        l.setLatitude(latLng.getLatitude());
        l.setLongitude(latLng.getLongitude());
        return l;
    }
}
