package com.openautodash.client;

import android.Manifest;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.navigation.NavController;
import androidx.navigation.fragment.NavHostFragment;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.NonNull;

import com.google.android.libraries.places.api.Places;
import com.google.android.libraries.places.api.model.AutocompletePrediction;
import com.google.android.libraries.places.api.model.Place;
import com.google.android.libraries.places.api.net.FetchPlaceRequest;
import com.google.android.libraries.places.api.net.FindAutocompletePredictionsRequest;
import com.google.android.libraries.places.api.net.PlacesClient;
import com.openautodash.client.services.ForegroundService;
import com.openautodash.client.ui.main.MainFragmentDirections;

import java.io.UnsupportedEncodingException;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends AppCompatActivity {
    private static final String TAG = "MainActivity";
    private static final int REQ_RUNTIME_PERMS = 4101;

    public NavController navController;
    private PlacesClient placesClient;
    private final Handler telemetryHandler = new Handler(Looper.getMainLooper());
    private final Runnable telemetryRequestLoop = new Runnable() {
        @Override
        public void run() {
            requestVehicleTelemetry();
            telemetryHandler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // 1. Enable Cookies for Redirect Following
        CookieHandler.setDefault(new CookieManager());

        initPlaces();

        NavHostFragment navHostFragment = (NavHostFragment) getSupportFragmentManager()
                .findFragmentById(R.id.navHostFragment);
        if (navHostFragment != null) {
            navController = navHostFragment.getNavController();
        }

        Uri locationUri = getIntent().getData();
        if (locationUri != null) {
            String location = locationUri.toString();
            Log.d(TAG, "onCreate: Location String :" + location);
            navController.navigate(MainFragmentDirections.actionMainFragmentToMapsFragment().setLocationUri(location));
        }
        if (hasRequiredRuntimePermissions()) {
            startScanningService();
        } else {
            requestRequiredRuntimePermissions();
        }

        if (savedInstanceState == null) {
            handleShareIntent(getIntent());
        }
    }

    private boolean hasRequiredRuntimePermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return true;
        }
        return ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
                && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestRequiredRuntimePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ActivityCompat.requestPermissions(this,
                    new String[]{
                            Manifest.permission.BLUETOOTH_ADVERTISE,
                            Manifest.permission.BLUETOOTH_CONNECT
                    },
                    REQ_RUNTIME_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_RUNTIME_PERMS) return;

        if (hasRequiredRuntimePermissions()) {
            Log.d(TAG, "Nearby permissions granted; starting foreground service");
            startScanningService();
        } else {
            Log.e(TAG, "Missing required Nearby permissions; BLE advertiser cannot start");
            Toast.makeText(this, "Nearby devices permission required for BLE connection", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShareIntent(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        telemetryHandler.removeCallbacks(telemetryRequestLoop);
        telemetryHandler.post(telemetryRequestLoop);
    }

    @Override
    protected void onStop() {
        telemetryHandler.removeCallbacks(telemetryRequestLoop);
        super.onStop();
    }

    private void requestVehicleTelemetry() {
        Intent intent = new Intent(this, ForegroundService.class);
        intent.setAction(ForegroundService.ACTION_REQUEST_TELEMETRY);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
    }

    private void handleShareIntent(Intent intent) {
        if (intent == null) return;

        String action = intent.getAction();
        String type = intent.getType();

        if (Intent.ACTION_SEND.equals(action) && type != null) {
            if ("text/plain".equals(type)) {
                String sharedText = intent.getStringExtra(Intent.EXTRA_TEXT);
                Log.d(TAG, "handleShareIntent: RAW SHARED TEXT RECEIVED:\n" + sharedText);
                if (sharedText != null) {
                    setIntent(new Intent(this, MainActivity.class));
                    processSharedText(sharedText);
                }
            }
        }
    }

    private void processSharedText(String sharedText) {
        Toast.makeText(this, "Processing Location...", Toast.LENGTH_SHORT).show();

        // 1. Extract Initial URL
        String url = extractUrl(sharedText);
        String textWithoutUrl = "";

        if (url != null) {
            textWithoutUrl = sharedText.replace(url, "").trim();
            textWithoutUrl = textWithoutUrl.replace("\n", ", ").trim();
            if (textWithoutUrl.endsWith(",")) textWithoutUrl = textWithoutUrl.substring(0, textWithoutUrl.length() - 1);
        } else {
            textWithoutUrl = sharedText.trim();
        }

        final String originalQuery = textWithoutUrl;
        final String rawUrl = url;

        ExecutorService executor = Executors.newSingleThreadExecutor();
        Handler handler = new Handler(Looper.getMainLooper());

        executor.execute(() -> {
            String resolvedUrl = null;
            double[] coords = null;
            String nameFromUrl = null;

            // 2. Resolve URL (Background)
            if (rawUrl != null) {
                // Ensure HTTPS
                String secureUrl = rawUrl.startsWith("http:") ? rawUrl.replace("http:", "https:") : rawUrl;

                resolvedUrl = resolveRedirects(secureUrl);
                Log.d(TAG, "Background: Resolved URL: " + resolvedUrl);

                if (resolvedUrl != null) {
                    coords = extractCoordinates(resolvedUrl);
                    nameFromUrl = extractNameFromUrl(resolvedUrl);
                }
            }

            // 3. Determine Final API Query
            String apiQuery = originalQuery;
            if (apiQuery.isEmpty() && nameFromUrl != null) {
                apiQuery = nameFromUrl;
                Log.d(TAG, "Background: Using Name extracted from URL for API Query: " + apiQuery);
            }

            // 4. Execute Logic on Main Thread
            final String finalApiQuery = apiQuery;
            final double[] finalCoords = coords;

            handler.post(() -> {
                if (!finalApiQuery.isEmpty()) {
                    attemptPlaceIdResolution(finalApiQuery, finalCoords, finalApiQuery);
                } else {
                    finalizeAndSend(finalCoords, "Shared Location", null);
                }
            });
        });
    }

    private void attemptPlaceIdResolution(String queryText, double[] fallbackCoords, String label) {
        FindAutocompletePredictionsRequest request = FindAutocompletePredictionsRequest.builder()
                .setQuery(queryText)
                .build();

        Log.d(TAG, "attemptPlaceIdResolution: Searching API for: " + queryText);

        placesClient.findAutocompletePredictions(request).addOnSuccessListener((response) -> {
            if (response.getAutocompletePredictions().size() > 0) {
                AutocompletePrediction prediction = response.getAutocompletePredictions().get(0);
                String placeId = prediction.getPlaceId();
                String placeName = prediction.getPrimaryText(null).toString();

                Log.d(TAG, "Places API Match: " + placeName + " (" + placeId + ")");
                fetchPlaceDetails(placeId, placeName);

            } else {
                Log.w(TAG, "Places API: No matches.");
                finalizeAndSend(fallbackCoords, label, null);
            }
        }).addOnFailureListener((exception) -> {
            Log.e(TAG, "Places API Error", exception);
            finalizeAndSend(fallbackCoords, label, null);
        });
    }

    private void fetchPlaceDetails(String placeId, String placeName) {
        List<Place.Field> placeFields = Arrays.asList(Place.Field.ID, Place.Field.NAME, Place.Field.LAT_LNG);
        FetchPlaceRequest request = FetchPlaceRequest.builder(placeId, placeFields).build();

        placesClient.fetchPlace(request).addOnSuccessListener((response) -> {
            Place place = response.getPlace();
            if (place.getLatLng() != null) {
                double lat = place.getLatLng().latitude;
                double lng = place.getLatLng().longitude;
                sendLocationToService(lat, lng, place.getName(), place.getId());
                Toast.makeText(this, "Sent Place: " + place.getName(), Toast.LENGTH_SHORT).show();
            }
        }).addOnFailureListener((exception) -> {
            Log.e(TAG, "Detail Fetch Failed", exception);
            Toast.makeText(this, "Error fetching details", Toast.LENGTH_SHORT).show();
        });
    }

    private void finalizeAndSend(double[] coords, String label, String placeId) {
        if (coords != null) {
            sendLocationToService(coords[0], coords[1], label, placeId);
            Toast.makeText(this, "Sent via Coordinates", Toast.LENGTH_SHORT).show();
        } else {
            Log.e(TAG, "FATAL: No Place ID and No Coordinates.");
            Toast.makeText(this, "Could not determine location.", Toast.LENGTH_SHORT).show();
        }
    }

    private void sendLocationToService(double lat, double lng, String label, String placeId) {
        Log.d(TAG, "Sending -> Lat:" + lat + " Lng:" + lng + " ID:" + placeId);
        Intent serviceIntent = new Intent(this, ForegroundService.class);
        serviceIntent.setAction("SEND_PIN");
        serviceIntent.putExtra("lat", lat);
        serviceIntent.putExtra("lng", lng);
        serviceIntent.putExtra("label", label);
        serviceIntent.putExtra("placeId", placeId);

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent);
        } else {
            startService(serviceIntent);
        }
    }

    // --- HELPERS ---

    private void initPlaces() {
        String apiKey = "";
        try {
            ApplicationInfo ai = getPackageManager().getApplicationInfo(getPackageName(), PackageManager.GET_META_DATA);
            Bundle bundle = ai.metaData;
            apiKey = bundle.getString("com.google.android.geo.API_KEY");
        } catch (Exception e) {
            Log.e(TAG, "Failed to load API KEY", e);
        }
        if (!Places.isInitialized() && apiKey != null && !apiKey.isEmpty()) {
            Places.initialize(getApplicationContext(), apiKey);
        }
        placesClient = Places.createClient(this);
    }

    private String extractUrl(String text) {
        if (text == null) return null;
        Pattern p = Pattern.compile("(https?:\\/\\/[^\\s]+)");
        Matcher m = p.matcher(text);
        if (m.find()) return m.group(1);
        return null;
    }

    // --- IMPROVED REDIRECT RESOLUTION ---
    private String resolveRedirects(String url) {
        String currentUrl = url;
        try {
            for (int i = 0; i < 10; i++) { // Increase hop limit
                Log.d(TAG, "Connecting to: " + currentUrl);
                HttpURLConnection con = (HttpURLConnection) new URL(currentUrl).openConnection();
                con.setInstanceFollowRedirects(false); // Manual handling is safer for debugging

                // Headers to mimic a real browser to avoid "Bot" blocking
                con.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/114.0.0.0 Mobile Safari/537.36");
                con.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8");
                con.setRequestProperty("Accept-Language", "en-US,en;q=0.5");
                con.setRequestProperty("Upgrade-Insecure-Requests", "1");

                con.setConnectTimeout(5000);
                con.setReadTimeout(5000);
                con.connect();

                int responseCode = con.getResponseCode();
                String locationHeader = con.getHeaderField("Location");

                Log.d(TAG, "Response: " + responseCode + " Location: " + locationHeader);

                if (responseCode >= 300 && responseCode <= 399 && locationHeader != null) {
                    currentUrl = locationHeader;
                } else {
                    // If we hit 200, check if we are still on a googleusercontent url (which means it didn't really redirect)
                    // If we are on maps.google.com or google.com/maps, we are good.
                    break;
                }
                con.disconnect();
            }
        } catch (Exception e) {
            Log.e(TAG, "Error resolving URL", e);
        }
        return currentUrl;
    }

    private double[] extractCoordinates(String url) {
        Pattern p1 = Pattern.compile("@(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)");
        Matcher m1 = p1.matcher(url);
        if (m1.find()) return new double[]{Double.parseDouble(m1.group(1)), Double.parseDouble(m1.group(2))};

        Pattern p2 = Pattern.compile("q=(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)");
        Matcher m2 = p2.matcher(url);
        if (m2.find()) return new double[]{Double.parseDouble(m2.group(1)), Double.parseDouble(m2.group(2))};

        try {
            Pattern pLat = Pattern.compile("!3d(-?\\d+\\.\\d+)");
            Pattern pLng = Pattern.compile("!4d(-?\\d+\\.\\d+)");
            Matcher mLat = pLat.matcher(url);
            Matcher mLng = pLng.matcher(url);
            if (mLat.find() && mLng.find()) return new double[]{Double.parseDouble(mLat.group(1)), Double.parseDouble(mLng.group(1))};
        } catch (Exception ignored) {}

        return null;
    }

    private String extractNameFromUrl(String url) {
        if (url == null) return null;
        try {
            // Regex for .../place/NAME/ or .../search/NAME/
            Pattern p = Pattern.compile("\\/(?:place|search)\\/([^\\/]+)");
            Matcher m = p.matcher(url);
            if (m.find()) {
                String encodedName = m.group(1);
                // Remove coordinates from name if present (e.g. Name/@lat,lng)
                if (encodedName.contains("@")) {
                    encodedName = encodedName.substring(0, encodedName.indexOf("@"));
                }
                String decoded = URLDecoder.decode(encodedName, "UTF-8");
                return decoded.replace("+", " ");
            }
        } catch (UnsupportedEncodingException e) {
            Log.e(TAG, "Error decoding name from URL", e);
        }
        return null;
    }

    private void startScanningService() {
        if (!isServiceRunning(ForegroundService.class)) {
            Intent serviceIntent = new Intent(this, ForegroundService.class);
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent);
            } else {
                startService(serviceIntent);
            }
        }
    }

    private boolean isServiceRunning(Class<?> serviceClass) {
        ActivityManager manager = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        for (ActivityManager.RunningServiceInfo service : manager.getRunningServices(Integer.MAX_VALUE)) {
            if (serviceClass.getName().equals(service.service.getClassName())) {
                return true;
            }
        }
        return false;
    }
}
