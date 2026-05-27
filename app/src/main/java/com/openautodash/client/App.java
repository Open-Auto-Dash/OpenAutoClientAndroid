package com.openautodash.client;

import android.app.Application;
import android.app.NotificationChannel;
import android.app.NotificationManager;

import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;

public class App extends Application {
    public static final String ForeGroundService = "foreground_service";

    @Override
    public void onCreate() {
        super.onCreate();

        initializeFirebase();
        createNotificationChannels();
    }

    private void initializeFirebase() {
        if (!FirebaseApp.getApps(this).isEmpty()) return;

        FirebaseOptions options = new FirebaseOptions.Builder()
                .setApplicationId("1:921816481561:android:4b51a8a0a61b9efef84f88")
                .setApiKey("AIzaSyBrjmWMrwxfpnP-TQVSBzkWEZ1w9DoSp10")
                .setProjectId("open-autodash")
                .setGcmSenderId("921816481561")
                .setDatabaseUrl("https://open-autodash-default-rtdb.firebaseio.com/")
                .setStorageBucket("open-autodash.appspot.com")
                .build();
        FirebaseApp.initializeApp(this, options);
    }

    private void createNotificationChannels() {
        NotificationManager manager = getSystemService(NotificationManager.class);

        NotificationChannel foregroundService = new NotificationChannel(
                ForeGroundService,
                "Foreground Service",
                NotificationManager.IMPORTANCE_DEFAULT
        );
        foregroundService.setDescription("Required notification to keep things running when device asleep");

        //Create notification channels.
        manager.createNotificationChannel(foregroundService);
    }
}
