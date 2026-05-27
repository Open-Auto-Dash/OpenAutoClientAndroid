package com.openautodash.client.ui.main;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.ViewModelProvider;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import com.google.android.gms.maps.CameraUpdateFactory;
import com.google.android.gms.maps.GoogleMap;
import com.google.android.gms.maps.OnMapReadyCallback;
import com.google.android.gms.maps.SupportMapFragment;
import com.google.android.gms.maps.model.CameraPosition;
import com.google.android.gms.maps.model.LatLng;
import com.google.android.gms.maps.model.MapStyleOptions;
import com.google.android.gms.maps.model.Marker;
import com.google.android.gms.maps.model.MarkerOptions;
import com.openautodash.client.R;

public class MapsFragment extends Fragment {
    private String locationUri;
    private MainViewModel viewModel;
    private GoogleMap map;
    private Marker vehicleMarker;
    private boolean cameraMovedToVehicle;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!"MyServiceData".equals(intent.getAction())) return;
            String telemetry = intent.getStringExtra("telemetry");
            if (telemetry != null && viewModel != null) {
                viewModel.updateTelemetry(telemetry);
            }
        }
    };


    private OnMapReadyCallback callback = new OnMapReadyCallback() {
        @Override
        public void onMapReady(GoogleMap googleMap) {
            map = googleMap;
            //Style the map
            googleMap.setMapStyle(
                    MapStyleOptions.loadRawResourceStyle(
                            requireContext(), R.raw.map_theme_night));

            LatLng sharedLocation = parseLocationUri(locationUri);
            if (sharedLocation != null) {
                googleMap.addMarker(new MarkerOptions().position(sharedLocation).title("Shared location"));
                googleMap.moveCamera(CameraUpdateFactory.newLatLngZoom(sharedLocation, 15));
            }
            observeVehicleLocation();
        }
    };

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater,
                             @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.fragment_maps, container, false);
        return view;
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        viewModel = new ViewModelProvider(requireActivity()).get(MainViewModel.class);
        LocalBroadcastManager.getInstance(requireContext()).registerReceiver(receiver, new IntentFilter("MyServiceData"));

        SupportMapFragment mapFragment =
                (SupportMapFragment) getChildFragmentManager().findFragmentById(R.id.map);
        if (mapFragment != null && mapFragment.getView() != null) {
            mapFragment.getView().setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.colorBold));
        }

        String args = MapsFragmentArgs.fromBundle(getArguments()).getLocationUri();
        if(args != null){
            locationUri = args;
        }

        if (mapFragment != null) {
            mapFragment.getMapAsync(callback);
        }
    }

    private void observeVehicleLocation() {
        if (viewModel == null) return;
        viewModel.getTelemetry().observe(getViewLifecycleOwner(), telemetry -> {
            if (map == null || Double.isNaN(telemetry.latitude) || Double.isNaN(telemetry.longitude)) return;

            LatLng vehicleLocation = new LatLng(telemetry.latitude, telemetry.longitude);
            if (vehicleMarker == null) {
                vehicleMarker = map.addMarker(new MarkerOptions()
                        .position(vehicleLocation)
                        .title("Vehicle location"));
            } else {
                vehicleMarker.setPosition(vehicleLocation);
            }

            if (!cameraMovedToVehicle) {
                CameraPosition cameraPosition = new CameraPosition(vehicleLocation, 16, 0, 0);
                map.animateCamera(CameraUpdateFactory.newCameraPosition(cameraPosition), 650, null);
                cameraMovedToVehicle = true;
            }
        });
    }

    private LatLng parseLocationUri(String uri) {
        if (uri == null || !uri.startsWith("geo:")) return null;
        try {
            String latLongStr = uri.split(":", 2)[1].split("\\?", 2)[0];
            String[] latLongArr = latLongStr.split(",", 2);
            if (latLongArr.length != 2) return null;
            return new LatLng(Double.parseDouble(latLongArr[0]), Double.parseDouble(latLongArr[1]));
        } catch (Exception ignored) {
            return null;
        }
    }

    @Override
    public void onDestroyView() {
        LocalBroadcastManager.getInstance(requireContext()).unregisterReceiver(receiver);
        map = null;
        vehicleMarker = null;
        super.onDestroyView();
    }
}
