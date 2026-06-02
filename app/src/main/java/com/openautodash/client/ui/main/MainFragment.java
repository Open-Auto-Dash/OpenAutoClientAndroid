package com.openautodash.client.ui.main;

import androidx.lifecycle.ViewModelProvider;
import androidx.activity.result.ActivityResultLauncher;
import androidx.appcompat.app.AlertDialog;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;
import androidx.navigation.Navigation;

import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.ImageButton;

import com.journeyapps.barcodescanner.ScanContract;
import com.journeyapps.barcodescanner.ScanOptions;
import com.openautodash.client.R;
import com.openautodash.client.pairing.ClientPairingManager;
import com.openautodash.client.services.ForegroundService;

import java.text.DateFormat;
import java.util.Date;
import java.util.List;

public class MainFragment extends Fragment {
    private static final String TAG = "MainFragment";

    private Button buttonClimate;
    private Button buttonControls;
    private Button buttonRoutines;
    private Button buttonLocation;
    private Button buttonOBDData;
    private Button buttonLock;
    private Button buttonIgnition;
    private ImageButton settingsIcon;
    private ClientPairingManager pairingManager;

    private ImageView bluetoothStatusIcon;
    private ImageView cloudStatusIcon;
    private ImageView ignitionIcon;
    private TextView speedText;
    private TextView outsideTempText;

    private MainViewModel mViewModel;

    private final ActivityResultLauncher<ScanOptions> qrScanner = registerForActivityResult(new ScanContract(), result -> {
        if (result.getContents() != null && getContext() != null) {
            Intent intent = new Intent(getContext(), ForegroundService.class);
            intent.setAction("PAIR_QR");
            intent.putExtra("qrPayload", result.getContents());
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                requireContext().startForegroundService(intent);
            } else {
                requireContext().startService(intent);
            }
        }
    });


    public static MainFragment newInstance() {
        return new MainFragment();
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mViewModel = new ViewModelProvider(requireActivity()).get(MainViewModel.class);
        pairingManager = new ClientPairingManager(requireContext());
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.fragment_main, container, false);

        buttonClimate = view.findViewById(R.id.b_main_climate);
        buttonControls = view.findViewById(R.id.b_main_controls);
        buttonRoutines = view.findViewById(R.id.b_main_routines);
        buttonLocation = view.findViewById(R.id.b_main_location);
        buttonOBDData = view.findViewById(R.id.b_main_obd);
        buttonLock = view.findViewById(R.id.b_main_lock);
        buttonIgnition = view.findViewById(R.id.b_main_ignition);
        settingsIcon = requireActivity().findViewById(R.id.ib_settings);

        bluetoothStatusIcon = view.findViewById(R.id.iv_main_bluetooth_status);
        cloudStatusIcon = view.findViewById(R.id.iv_main_cloud_status);
        ignitionIcon = view.findViewById(R.id.iv_main_ignition);
        speedText = view.findViewById(R.id.tv_main_speed);
        outsideTempText = view.findViewById(R.id.tv_main_out_temp);
        loadStoredConnectionState();

        LocalBroadcastManager.getInstance(getContext()).registerReceiver(receiver, new IntentFilter("MyServiceData"));
        requestCurrentServiceStatus();
        observeViewModel();

        setClickListeners(view);
        return view;
    }

    @Override
    public void onResume() {
        super.onResume();
        attachSettingsClickListener();
    }

    private BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if ("MyServiceData".equals(intent.getAction())) {
                String data = intent.getStringExtra("data");
                String telemetry = intent.getStringExtra("telemetry");
                updateConnectionStateFromIntent(intent);
                if (data != null) {
                    Log.d(TAG, "Received status: " + data);
                    mViewModel.updateConnectionStatus(data);
                }
                if (telemetry != null) {
                    Log.d(TAG, "Received telemetry: " + telemetry);
                    mViewModel.updateTelemetry(telemetry);
                }
            }
        }
    };

    private void observeViewModel() {
        mViewModel.getConnectionState().observe(getViewLifecycleOwner(), this::renderConnectionState);
        mViewModel.getTelemetry().observe(getViewLifecycleOwner(), telemetry -> {
            speedText.setText(telemetry.speedDisplay());
            outsideTempText.setText(telemetry.outsideTempDisplay());
        });
    }

    private void loadStoredConnectionState() {
        Context context = requireContext();
        mViewModel.updateConnectionState(
                context.getSharedPreferences(ForegroundService.STATUS_PREFS, Context.MODE_PRIVATE)
                        .getBoolean(ForegroundService.KEY_BLE_CONNECTED, false),
                context.getSharedPreferences(ForegroundService.STATUS_PREFS, Context.MODE_PRIVATE)
                        .getBoolean(ForegroundService.KEY_BLE_AUTHENTICATED, false),
                false,
                false,
                false,
                context.getSharedPreferences(ForegroundService.STATUS_PREFS, Context.MODE_PRIVATE)
                        .getBoolean(ForegroundService.KEY_CAR_ON, false)
        );
    }

    private void updateConnectionStateFromIntent(Intent intent) {
        mViewModel.updateConnectionState(
                intent.getBooleanExtra(ForegroundService.KEY_BLE_CONNECTED, false),
                intent.getBooleanExtra(ForegroundService.KEY_BLE_AUTHENTICATED, false),
                intent.getBooleanExtra(ForegroundService.KEY_CLOUD_KNOWN, false),
                intent.getBooleanExtra(ForegroundService.KEY_CLOUD_CONNECTED, false),
                intent.getBooleanExtra(ForegroundService.KEY_CLOUD_ONLINE, false),
                intent.getBooleanExtra(ForegroundService.KEY_CAR_ON, false)
        );
    }

    private void renderConnectionState(MainViewModel.ConnectionState state) {
        if (bluetoothStatusIcon != null) {
            bluetoothStatusIcon.setImageResource(state.bleAuthenticated
                    ? R.drawable.ic_bluetooth_authenticated
                    : R.drawable.ic_bluetooth_connected);
            bluetoothStatusIcon.setAlpha(state.bleConnected ? 1.0f : 0.28f);
        }
        if (cloudStatusIcon != null) {
            if (!state.cloudKnown) {
                cloudStatusIcon.setImageResource(R.drawable.ic_cloud_connected);
                cloudStatusIcon.setAlpha(0.28f);
            } else {
                cloudStatusIcon.setImageResource(state.cloudOnline
                        ? R.drawable.ic_cloud_connected
                        : R.drawable.ic_cloud_offline);
                cloudStatusIcon.setAlpha(1.0f);
            }
        }
        if (ignitionIcon != null) {
            ignitionIcon.setImageResource(state.carOn
                    ? R.drawable.ic_ignition_on
                    : R.drawable.ic_ignition_off);
        }
    }


    private void setClickListeners(View view){
        buttonClimate.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {

            }
        });

        buttonControls.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {

            }
        });

        buttonRoutines.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {

            }
        });

        buttonLocation.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Navigation.findNavController(view).navigate(R.id.action_mainFragment_to_mapsFragment);
            }
        });

        buttonOBDData.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {

            }
        });

        buttonLock.setOnClickListener(v -> sendVehicleCommand("LOCK"));
        buttonIgnition.setOnClickListener(v -> sendVehicleCommand("POWER_TOGGLE"));

        attachSettingsClickListener();
    }

    private void attachSettingsClickListener() {
        if (getActivity() == null) return;
        settingsIcon = requireActivity().findViewById(R.id.ib_settings);
        if (settingsIcon == null) return;
        settingsIcon.setOnClickListener(v -> showVehicleSettingsDialog());
        settingsIcon.bringToFront();
    }

    private void sendVehicleCommand(String command) {
        Intent intent = new Intent(requireContext(), ForegroundService.class);
        intent.setAction(ForegroundService.ACTION_SEND_COMMAND);
        intent.putExtra("command", command);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            requireContext().startForegroundService(intent);
        } else {
            requireContext().startService(intent);
        }
    }

    private void showVehicleSettingsDialog() {
        if (getContext() == null) return;

        LinearLayout container = new LinearLayout(requireContext());
        container.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (20 * getResources().getDisplayMetrics().density);
        container.setPadding(padding, padding / 2, padding, 0);

        Button addVehicle = new Button(requireContext());
        addVehicle.setText("Add New Vehicle");
        container.addView(addVehicle, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        ));

        TextView title = new TextView(requireContext());
        title.setText("Paired Vehicles");
        title.setTextSize(16);
        title.setPadding(0, padding, 0, padding / 2);
        container.addView(title);

        renderPairedVehicles(container, padding);

        AlertDialog dialog = new AlertDialog.Builder(requireContext())
                .setTitle("Settings")
                .setView(container)
                .setNegativeButton("Close", null)
                .create();

        addVehicle.setOnClickListener(v -> {
            dialog.dismiss();
            launchPairingScanner();
        });

        dialog.show();
    }

    private void renderPairedVehicles(LinearLayout container, int padding) {
        List<ClientPairingManager.PairedDash> dashes = pairingManager.getPairedDashes();
        if (dashes.isEmpty()) {
            TextView empty = new TextView(requireContext());
            empty.setText("No paired vehicles");
            empty.setPadding(0, padding / 2, 0, 0);
            container.addView(empty);
            return;
        }

        for (ClientPairingManager.PairedDash dash : dashes) {
            LinearLayout row = new LinearLayout(requireContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, padding / 3, 0, padding / 3);

            TextView text = new TextView(requireContext());
            String pairedAt = dash.pairedAt > 0
                    ? DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(dash.pairedAt))
                    : "Unknown date";
            text.setText(dash.dashName
                    + "\nVehicle ID: " + dash.dashId
                    + "\nCommand secret: " + dash.rootSecret
                    + "\nPaired " + pairedAt);
            text.setTextIsSelectable(true);

            Button delete = new Button(requireContext());
            delete.setText("Delete");
            delete.setOnClickListener(v -> {
                pairingManager.deletePairedDash(dash.dashId);
                Intent intent = new Intent(requireContext(), ForegroundService.class);
                intent.setAction("PAIRING_DELETED");
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    requireContext().startForegroundService(intent);
                } else {
                    requireContext().startService(intent);
                }
                row.setVisibility(View.GONE);
            });

            row.addView(text, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
            row.addView(delete, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
            ));
            container.addView(row);
        }
    }

    private void launchPairingScanner() {
        ScanOptions options = new ScanOptions();
        options.setPrompt("Scan the OpenAutoDash pairing QR");
        options.setBeepEnabled(false);
        options.setOrientationLocked(false);
        qrScanner.launch(options);
    }

    private void requestCurrentServiceStatus() {
        Intent intent = new Intent(requireContext(), ForegroundService.class);
        intent.setAction(ForegroundService.ACTION_REQUEST_STATUS);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            requireContext().startForegroundService(intent);
        } else {
            requireContext().startService(intent);
        }
    }

    @Override
    public void onDestroyView() {
        if (settingsIcon != null) settingsIcon.setOnClickListener(null);
        LocalBroadcastManager.getInstance(requireContext()).unregisterReceiver(receiver);
        super.onDestroyView();
    }
}
