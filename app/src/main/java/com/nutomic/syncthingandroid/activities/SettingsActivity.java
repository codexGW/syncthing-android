package com.nutomic.syncthingandroid.activities;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.AsyncTask;
import android.os.Build;
import android.os.Bundle;
import android.preference.CheckBoxPreference;
import android.preference.EditTextPreference;
import android.preference.ListPreference;
import android.preference.Preference;
import android.preference.PreferenceGroup;
import android.preference.PreferenceFragment;
import android.preference.PreferenceScreen;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.TaskStackBuilder;
import android.text.TextUtils;
import android.util.Log;
import android.widget.ListAdapter;
import android.widget.Toast;

import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.collect.Iterables;
import com.google.gson.Gson;
import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.model.Config;
import com.nutomic.syncthingandroid.model.Device;
import com.nutomic.syncthingandroid.model.Options;
import com.nutomic.syncthingandroid.service.Constants;
import com.nutomic.syncthingandroid.service.NotificationHandler;
import com.nutomic.syncthingandroid.service.RestApi;
import com.nutomic.syncthingandroid.service.SyncthingService;
import com.nutomic.syncthingandroid.util.Languages;
import com.nutomic.syncthingandroid.util.Util;
import com.nutomic.syncthingandroid.views.WifiSsidPreference;

import java.lang.ref.WeakReference;
import java.security.InvalidParameterException;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

import javax.inject.Inject;

import eu.chainfire.libsuperuser.Shell;

public class SettingsActivity extends SyncthingActivity {

    public static final String EXTRA_OPEN_SUB_PREF_SCREEN =
            "com.nutomic.syncthingandroid.activities.SettingsActivity.OPEN_SUB_PREF_SCREEN";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_preferences);
        setTitle(R.string.settings_title);

        SettingsFragment settingsFragment = new SettingsFragment();
        Bundle bundle = new Bundle();
        bundle.putString(EXTRA_OPEN_SUB_PREF_SCREEN, getIntent().getStringExtra(EXTRA_OPEN_SUB_PREF_SCREEN));
        settingsFragment.setArguments(bundle);
        getFragmentManager().beginTransaction()
                .replace(R.id.settings_container, settingsFragment)
                .commit();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == Constants.PermissionRequestType.LOCATION.ordinal()) {
            boolean granted = grantResults.length > 0;
            for (int i = 0; i < grantResults.length; i++) {
                if (grantResults[i] != PackageManager.PERMISSION_GRANTED) {
                    granted = false;
                    break;
                }
            }
            if (granted) {
                this.startService(new Intent(this, SyncthingService.class)
                        .setAction(SyncthingService.ACTION_REFRESH_NETWORK_INFO));
            } else {
                Util.getAlertDialogBuilder(this)
                        .setTitle(R.string.sync_only_wifi_ssids_location_permission_rejected_dialog_title)
                        .setMessage(R.string.sync_only_wifi_ssids_location_permission_rejected_dialog_content)
                        .setPositiveButton(android.R.string.ok, null).show();
            }
        }
    }

    /**
     * Pure-JVM state holder for Syncthing preferences inside {@link SettingsFragment}.
     * Preserves unsaved edits and their original baselines across background {@code ACTIVE}
     * refreshes, and keeps the displayed local-device baseline so concurrent external renames
     * surface as conflicts rather than being silently overwritten.
     */
    public static final class SettingsBuffer {
        private static final Gson GSON = new Gson();

        public Options baselineOptions;
        public Options editedOptions;
        public Config.Gui baselineGui;
        public Config.Gui editedGui;
        public Device baselineLocalDevice;
        boolean pendingLocalDeviceReload = false;
        final Set<String> dirtyKeys = new HashSet<>();

        public boolean hasInitializedConfig() {
            return baselineOptions != null && editedOptions != null
                    && baselineGui != null && editedGui != null;
        }

        /**
         * Refreshes clean fields from cache while preserving dirty fields and their original
         * baselines. Returns {@code true} when {@link #baselineLocalDevice} was initialized or
         * reloaded from {@code freshLocalDevice} so the UI can update the displayed name.
         */
        public boolean applyRefresh(
                @Nullable Options freshOptions,
                @Nullable Config.Gui freshGui,
                @Nullable Device freshLocalDevice,
                @Nullable String openDialogKey) {
            boolean localDeviceUpdated = false;
            if (freshLocalDevice != null
                    && (baselineLocalDevice == null
                            || (pendingLocalDeviceReload && !"deviceName".equals(openDialogKey)))) {
                baselineLocalDevice = copyDevice(freshLocalDevice);
                pendingLocalDeviceReload = false;
                localDeviceUpdated = true;
            }
            if (freshOptions == null || freshGui == null) {
                return localDeviceUpdated;
            }
            if (!hasInitializedConfig()) {
                baselineOptions = copyOptions(freshOptions);
                editedOptions = copyOptions(freshOptions);
                baselineGui = copyGui(freshGui);
                editedGui = copyGui(freshGui);
                return localDeviceUpdated;
            }
            if (!isProtected("listenAddresses", openDialogKey)) {
                baselineOptions.listenAddresses = cloneStringArray(freshOptions.listenAddresses);
                editedOptions.listenAddresses = cloneStringArray(freshOptions.listenAddresses);
            }
            if (!isProtected("maxRecvKbps", openDialogKey)) {
                baselineOptions.maxRecvKbps = freshOptions.maxRecvKbps;
                editedOptions.maxRecvKbps = freshOptions.maxRecvKbps;
            }
            if (!isProtected("maxSendKbps", openDialogKey)) {
                baselineOptions.maxSendKbps = freshOptions.maxSendKbps;
                editedOptions.maxSendKbps = freshOptions.maxSendKbps;
            }
            if (!isProtected("natEnabled", openDialogKey)) {
                baselineOptions.natEnabled = freshOptions.natEnabled;
                editedOptions.natEnabled = freshOptions.natEnabled;
            }
            if (!isProtected("localAnnounceEnabled", openDialogKey)) {
                baselineOptions.localAnnounceEnabled = freshOptions.localAnnounceEnabled;
                editedOptions.localAnnounceEnabled = freshOptions.localAnnounceEnabled;
            }
            if (!isProtected("globalAnnounceEnabled", openDialogKey)) {
                baselineOptions.globalAnnounceEnabled = freshOptions.globalAnnounceEnabled;
                editedOptions.globalAnnounceEnabled = freshOptions.globalAnnounceEnabled;
            }
            if (!isProtected("relaysEnabled", openDialogKey)) {
                baselineOptions.relaysEnabled = freshOptions.relaysEnabled;
                editedOptions.relaysEnabled = freshOptions.relaysEnabled;
            }
            if (!isProtected("globalAnnounceServers", openDialogKey)) {
                baselineOptions.globalAnnounceServers = cloneStringArray(freshOptions.globalAnnounceServers);
                editedOptions.globalAnnounceServers = cloneStringArray(freshOptions.globalAnnounceServers);
            }
            if (!isProtected("urAccepted", openDialogKey)) {
                baselineOptions.urAccepted = freshOptions.urAccepted;
                editedOptions.urAccepted = freshOptions.urAccepted;
            }
            if (!isProtected("address", openDialogKey)) {
                baselineGui.address = freshGui.address;
                editedGui.address = freshGui.address;
            }
            return localDeviceUpdated;
        }

        boolean isProtected(String key, @Nullable String openDialogKey) {
            return dirtyKeys.contains(key) || key.equals(openDialogKey);
        }

        void markDirty(String key) {
            dirtyKeys.add(key);
        }

        boolean hasDirtyConfig() {
            return !dirtyKeys.isEmpty();
        }

        void clearDirty() {
            dirtyKeys.clear();
        }

        @Nullable
        public Device captureDeviceRenameBaseline(@Nullable Device fallbackCurrentDevice) {
            if (baselineLocalDevice != null) {
                return copyDevice(baselineLocalDevice);
            }
            return fallbackCurrentDevice != null ? copyDevice(fallbackCurrentDevice) : null;
        }

        public void onLocalDeviceRenameSucceeded(@Nullable Device updatedDevice) {
            if (updatedDevice != null) {
                baselineLocalDevice = copyDevice(updatedDevice);
            }
            pendingLocalDeviceReload = false;
        }

        /**
         * Handles a failed/conflicted local-device rename. If {@code currentCachedDevice} already
         * reflects a refreshed server name different from {@code baselineAttempted}, applies it
         * immediately and returns {@code true}; otherwise marks the local device to refresh when
         * the asynchronous config reload delivers its {@code ACTIVE} notification.
         */
        public boolean onLocalDeviceRenameFailed(
                @Nullable Device baselineAttempted,
                @Nullable Device currentCachedDevice) {
            if (currentCachedDevice != null && baselineAttempted != null
                    && !Objects.equals(currentCachedDevice.name, baselineAttempted.name)) {
                baselineLocalDevice = copyDevice(currentCachedDevice);
                pendingLocalDeviceReload = false;
                return true;
            }
            pendingLocalDeviceReload = true;
            return false;
        }

        public void resetLocalDeviceBaseline(@Nullable Device freshLocalDevice) {
            baselineLocalDevice = freshLocalDevice != null ? copyDevice(freshLocalDevice) : null;
            pendingLocalDeviceReload = false;
        }

        public static Options copyOptions(Options src) {
            return GSON.fromJson(GSON.toJson(src), Options.class);
        }

        public static Config.Gui copyGui(Config.Gui src) {
            return GSON.fromJson(GSON.toJson(src), Config.Gui.class);
        }

        public static Device copyDevice(Device src) {
            return GSON.fromJson(GSON.toJson(src), Device.class);
        }

        private static String[] cloneStringArray(@Nullable String[] src) {
            return src != null ? src.clone() : null;
        }
    }

    public static class SettingsFragment extends PreferenceFragment
            implements SyncthingActivity.OnServiceConnectedListener,
            SyncthingService.OnServiceStateChangeListener, Preference.OnPreferenceChangeListener,
            Preference.OnPreferenceClickListener {

        private static final String TAG = "SettingsFragment";
        private static final String KEY_EXPORT_CONFIG = "export_config";
        private static final String KEY_IMPORT_CONFIG = "import_config";
        private static final String KEY_OPEN_LOG = "open_log";
        private static final String KEY_UNDO_IGNORED_DEVICES_FOLDERS = "undo_ignored_devices_folders";
        private static final String KEY_ST_RESET_DATABASE = "st_reset_database";
        private static final String KEY_ST_RESET_DELTAS = "st_reset_deltas";

        @Inject NotificationHandler mNotificationHandler;
        @Inject SharedPreferences mPreferences;

        private PreferenceGroup    mCategoryRunConditions;
        private CheckBoxPreference mRunConditions;
        private CheckBoxPreference mStartServiceOnBoot;
        private ListPreference     mPowerSource;
        private CheckBoxPreference mRunOnMobileData;
        private CheckBoxPreference mRunOnWifi;
        private CheckBoxPreference mRunOnMeteredWifi;
        private WifiSsidPreference mWifiSsidWhitelist;
        private CheckBoxPreference mRunInFlightMode;

        private Preference         mCategorySyncthingOptions;
        private EditTextPreference mDeviceName;
        private EditTextPreference mListenAddresses;
        private EditTextPreference mMaxRecvKbps;
        private EditTextPreference mMaxSendKbps;
        private CheckBoxPreference mNatEnabled;
        private CheckBoxPreference mLocalAnnounceEnabled;
        private CheckBoxPreference mGlobalAnnounceEnabled;
        private CheckBoxPreference mRelaysEnabled;
        private EditTextPreference mGlobalAnnounceServers;
        private EditTextPreference mAddress;
        private CheckBoxPreference mUrAccepted;

        private Preference mCategoryBackup;

        /* Experimental options */
        private CheckBoxPreference mUseRoot;
        private CheckBoxPreference mUseWakelock;
        private CheckBoxPreference mUseTor;
        private EditTextPreference mSocksProxyAddress;
        private EditTextPreference mHttpProxyAddress;

        private Preference mSyncthingVersion;

        private SyncthingService mSyncthingService;
        private RestApi mApi;

        private final SettingsBuffer mSettingsBuffer = new SettingsBuffer();
        private Options mOptions;
        private Config.Gui mGui;
        private Options mBaselineOptions;
        private Config.Gui mBaselineGui;
        private boolean mDeviceNameDisplayed = false;

        private boolean mPendingSyncthingConfig = false;
        private boolean mPendingAppRestart = false;

        /**
         * Indicates if run conditions were changed and need to be
         * re-evaluated when the user leaves the preferences screen.
         */
        private Boolean mPendingRunConditions = false;

        @Override
        public void onCreate(@Nullable Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            ((SyncthingApp) getActivity().getApplication()).component().inject(this);
            ((SyncthingActivity) getActivity()).registerOnServiceConnectedListener(this);
        }

        /**
         * Loads layout, sets version from Rest API.
         *
         * Manual target API as we manually check if ActionBar is available (for ActionBar back button).
         */
        @Override
        public void onActivityCreated(Bundle savedInstanceState) {
            super.onActivityCreated(savedInstanceState);

            addPreferencesFromResource(R.xml.app_settings);
            PreferenceScreen screen = getPreferenceScreen();
            mRunConditions =
                    (CheckBoxPreference) findPreference(Constants.PREF_RUN_CONDITIONS);
            mStartServiceOnBoot =
                    (CheckBoxPreference) findPreference(Constants.PREF_START_SERVICE_ON_BOOT);
            mPowerSource =
                    (ListPreference) findPreference(Constants.PREF_POWER_SOURCE);
            mRunOnMobileData =
                    (CheckBoxPreference) findPreference(Constants.PREF_RUN_ON_WIFI);
            mRunOnWifi =
                    (CheckBoxPreference) findPreference(Constants.PREF_RUN_ON_WIFI);
            mRunOnMeteredWifi =
                    (CheckBoxPreference) findPreference(Constants.PREF_RUN_ON_METERED_WIFI);
            mWifiSsidWhitelist =
                    (WifiSsidPreference) findPreference(Constants.PREF_WIFI_SSID_WHITELIST);
            mRunInFlightMode =
                    (CheckBoxPreference) findPreference(Constants.PREF_RUN_IN_FLIGHT_MODE);

            ListPreference languagePref = (ListPreference) findPreference(Languages.PREFERENCE_LANGUAGE);
            PreferenceScreen categoryBehaviour = (PreferenceScreen) findPreference("category_behaviour");
            if (Build.VERSION.SDK_INT >= 24) {
                categoryBehaviour.removePreference(languagePref);
            } else {
                Languages languages = new Languages(getActivity());
                languagePref.setDefaultValue(Languages.USE_SYSTEM_DEFAULT);
                languagePref.setEntries(languages.getAllNames());
                languagePref.setEntryValues(languages.getSupportedLocales());
                languagePref.setOnPreferenceChangeListener((p, o) -> {
                    languages.forceChangeLanguage(getActivity(), (String) o);
                    return false;
                });
            }

            mDeviceName             = (EditTextPreference) findPreference("deviceName");
            mListenAddresses        = (EditTextPreference) findPreference("listenAddresses");
            mMaxRecvKbps            = (EditTextPreference) findPreference("maxRecvKbps");
            mMaxSendKbps            = (EditTextPreference) findPreference("maxSendKbps");
            mNatEnabled             = (CheckBoxPreference) findPreference("natEnabled");
            mLocalAnnounceEnabled   = (CheckBoxPreference) findPreference("localAnnounceEnabled");
            mGlobalAnnounceEnabled  = (CheckBoxPreference) findPreference("globalAnnounceEnabled");
            mRelaysEnabled          = (CheckBoxPreference) findPreference("relaysEnabled");
            mGlobalAnnounceServers  = (EditTextPreference) findPreference("globalAnnounceServers");
            mAddress                = (EditTextPreference) findPreference("address");
            mUrAccepted             = (CheckBoxPreference) findPreference("urAccepted");

            mCategoryBackup         = findPreference("category_backup");
            Preference exportConfig = findPreference("export_config");
            Preference importConfig = findPreference("import_config");

            Preference undoIgnoredDevicesFolders    = findPreference(KEY_UNDO_IGNORED_DEVICES_FOLDERS);
            Preference openLog                      = findPreference(KEY_OPEN_LOG);
            Preference debugFacilitiesEnabled       = findPreference(Constants.PREF_DEBUG_FACILITIES_ENABLED);
            Preference environmentVariables         = findPreference("environment_variables");
            Preference stResetDatabase              = findPreference("st_reset_database");
            Preference stResetDeltas                = findPreference("st_reset_deltas");

            mUseRoot                        = (CheckBoxPreference) findPreference(Constants.PREF_USE_ROOT);
            mUseWakelock                    = (CheckBoxPreference) findPreference(Constants.PREF_USE_WAKE_LOCK);
            mUseTor                         = (CheckBoxPreference) findPreference(Constants.PREF_USE_TOR);
            mSocksProxyAddress              = (EditTextPreference) findPreference(Constants.PREF_SOCKS_PROXY_ADDRESS);
            mHttpProxyAddress               = (EditTextPreference) findPreference(Constants.PREF_HTTP_PROXY_ADDRESS);

            mSyncthingVersion       = findPreference("syncthing_version");
            Preference appVersion   = screen.findPreference("app_version");

            mRunOnMeteredWifi.setEnabled(mRunOnWifi.isChecked());
            mWifiSsidWhitelist.setEnabled(mRunOnWifi.isChecked());

            mCategorySyncthingOptions = findPreference("category_syncthing_options");
            setPreferenceCategoryChangeListener(mCategorySyncthingOptions, this::onSyncthingPreferenceChange);
            mCategoryRunConditions = (PreferenceGroup) findPreference("category_run_conditions");
            setPreferenceCategoryChangeListener(mCategoryRunConditions, this::onRunConditionPreferenceChange);

            if (!mRunConditions.isChecked()) {
                for (int index = 1; index < mCategoryRunConditions.getPreferenceCount(); ++index) {
                    mCategoryRunConditions.getPreference(index).setEnabled(false);
                }
            }

            exportConfig.setOnPreferenceClickListener(this);
            importConfig.setOnPreferenceClickListener(this);

            undoIgnoredDevicesFolders.setOnPreferenceClickListener(this);
            if (openLog != null) {
                openLog.setOnPreferenceClickListener(this);
            }
            debugFacilitiesEnabled.setOnPreferenceChangeListener(this);
            environmentVariables.setOnPreferenceChangeListener(this);
            stResetDatabase.setOnPreferenceClickListener(this);
            stResetDeltas.setOnPreferenceClickListener(this);

            /* Experimental options */
            mUseRoot.setOnPreferenceClickListener(this);
            mUseWakelock.setOnPreferenceChangeListener(this);
            mUseTor.setOnPreferenceChangeListener(this);

            mSocksProxyAddress.setEnabled(!(Boolean) mUseTor.isChecked());
            mSocksProxyAddress.setOnPreferenceChangeListener(this);
            mHttpProxyAddress.setEnabled(!(Boolean) mUseTor.isChecked());
            mHttpProxyAddress.setOnPreferenceChangeListener(this);

            /* Initialize summaries */
            screen.findPreference(Constants.PREF_POWER_SOURCE).setSummary(mPowerSource.getEntry());
            String wifiSsidSummary = TextUtils.join(", ", mPreferences.getStringSet(Constants.PREF_WIFI_SSID_WHITELIST, new HashSet<>()));
            screen.findPreference(Constants.PREF_WIFI_SSID_WHITELIST).setSummary(TextUtils.isEmpty(wifiSsidSummary) ?
                getString(R.string.run_on_all_wifi_networks) :
                getString(R.string.run_on_whitelisted_wifi_networks, wifiSsidSummary)
            );
            handleSocksProxyPreferenceChange(screen.findPreference(Constants.PREF_SOCKS_PROXY_ADDRESS),  mPreferences.getString(Constants.PREF_SOCKS_PROXY_ADDRESS, ""));
            handleHttpProxyPreferenceChange(screen.findPreference(Constants.PREF_HTTP_PROXY_ADDRESS), mPreferences.getString(Constants.PREF_HTTP_PROXY_ADDRESS, ""));

            ListPreference themePreference = (ListPreference) findPreference(Constants.PREF_APP_THEME);
            themePreference.setOnPreferenceChangeListener(this);

            try {
                appVersion.setSummary(getActivity().getPackageManager()
                        .getPackageInfo(getActivity().getPackageName(), 0).versionName);
            } catch (PackageManager.NameNotFoundException e) {
                Log.d(TAG, "Failed to get app version name");
            }

            openSubPrefScreen(screen);
        }

        private void openSubPrefScreen(PreferenceScreen prefScreen) {
            Bundle bundle = getArguments();
            if (bundle == null) {
                return;
            }
            String openSubPrefScreen = bundle.getString(EXTRA_OPEN_SUB_PREF_SCREEN, "");
            // Open sub preferences screen if EXTRA_OPEN_SUB_PREF_SCREEN was passed in bundle.
            if (openSubPrefScreen != null && !TextUtils.isEmpty(openSubPrefScreen)) {
                Log.v(TAG, "Transitioning to pref screen " + openSubPrefScreen);
                PreferenceScreen categoryRunConditions = (PreferenceScreen) findPreference(openSubPrefScreen);
                final ListAdapter listAdapter = prefScreen.getRootAdapter();
                final int itemsCount = listAdapter.getCount();
                for (int itemNumber = 0; itemNumber < itemsCount; ++itemNumber) {
                    if (listAdapter.getItem(itemNumber).equals(categoryRunConditions)) {
                        // Simulates click on the sub-preference
                        prefScreen.onItemClick(null, null, itemNumber, 0);
                        break;
                    }
                }
            }
        }

        @Override
        public void onServiceConnected() {
            Log.v(TAG, "onServiceConnected");
            if (getActivity() == null)
                return;

            mSyncthingService = ((SyncthingActivity) getActivity()).getService();
            mSyncthingService.registerOnServiceStateChangeListener(this);
        }

        @Override
        public void onServiceStateChange(SyncthingService.State currentState) {
            mApi = mSyncthingService.getApi();
            boolean isSyncthingRunning = (mApi != null) &&
                mApi.isConfigLoaded() &&
                (currentState == SyncthingService.State.ACTIVE);
            mCategorySyncthingOptions.setEnabled(isSyncthingRunning);
            mCategoryBackup.setEnabled(isSyncthingRunning);

            if (!isSyncthingRunning)
                return;

            mSyncthingVersion.setSummary(mApi.getVersion());
            String openDialogKey = findOpenEditDialogKey();
            boolean localDeviceUpdated = mSettingsBuffer.applyRefresh(
                    mApi.getOptions(),
                    mApi.getGui(),
                    mApi.getLocalDevice(),
                    openDialogKey);
            mOptions = mSettingsBuffer.editedOptions;
            mGui = mSettingsBuffer.editedGui;
            mBaselineOptions = mSettingsBuffer.baselineOptions;
            mBaselineGui = mSettingsBuffer.baselineGui;

            Joiner joiner = Joiner.on(", ");
            if ((localDeviceUpdated || !mDeviceNameDisplayed)
                    && mSettingsBuffer.baselineLocalDevice != null
                    && !"deviceName".equals(openDialogKey)) {
                mDeviceName.setText(mSettingsBuffer.baselineLocalDevice.name);
                mDeviceNameDisplayed = true;
            }
            if (!mSettingsBuffer.isProtected("listenAddresses", openDialogKey)) {
                mListenAddresses.setText(joiner.join(mOptions.listenAddresses));
            }
            if (!mSettingsBuffer.isProtected("maxRecvKbps", openDialogKey)) {
                mMaxRecvKbps.setText(Integer.toString(mOptions.maxRecvKbps));
            }
            if (!mSettingsBuffer.isProtected("maxSendKbps", openDialogKey)) {
                mMaxSendKbps.setText(Integer.toString(mOptions.maxSendKbps));
            }
            if (!mSettingsBuffer.isProtected("natEnabled", openDialogKey)) {
                mNatEnabled.setChecked(mOptions.natEnabled);
            }
            if (!mSettingsBuffer.isProtected("localAnnounceEnabled", openDialogKey)) {
                mLocalAnnounceEnabled.setChecked(mOptions.localAnnounceEnabled);
            }
            if (!mSettingsBuffer.isProtected("globalAnnounceEnabled", openDialogKey)) {
                mGlobalAnnounceEnabled.setChecked(mOptions.globalAnnounceEnabled);
            }
            if (!mSettingsBuffer.isProtected("relaysEnabled", openDialogKey)) {
                mRelaysEnabled.setChecked(mOptions.relaysEnabled);
            }
            if (!mSettingsBuffer.isProtected("globalAnnounceServers", openDialogKey)) {
                mGlobalAnnounceServers.setText(joiner.join(mOptions.globalAnnounceServers));
            }
            if (!mSettingsBuffer.isProtected("address", openDialogKey)) {
                mAddress.setText(mGui.address);
            }
            if (!mSettingsBuffer.isProtected("urAccepted", openDialogKey)) {
                mUrAccepted.setChecked(mOptions.isUsageReportingAccepted(mApi.getUrVersionMax()));
            }
        }

        @Nullable
        private String findOpenEditDialogKey() {
            EditTextPreference[] editPrefs = new EditTextPreference[]{
                    mDeviceName, mListenAddresses, mMaxRecvKbps, mMaxSendKbps,
                    mGlobalAnnounceServers, mAddress
            };
            for (EditTextPreference pref : editPrefs) {
                if (pref != null && pref.getDialog() != null && pref.getDialog().isShowing()) {
                    return pref.getKey();
                }
            }
            return null;
        }

        @Override
        public void onDestroy() {
            if (mSyncthingService != null) {
                mSyncthingService.unregisterOnServiceStateChangeListener(this);
            }
            super.onDestroy();
        }

        private void setPreferenceCategoryChangeListener(
                Preference category, Preference.OnPreferenceChangeListener listener) {
            PreferenceScreen ps = (PreferenceScreen) category;
            for (int i = 0; i < ps.getPreferenceCount(); i++) {
                Preference p = ps.getPreference(i);
                p.setOnPreferenceChangeListener(listener);
            }
        }

        public boolean onRunConditionPreferenceChange(Preference preference, Object o) {
            switch (preference.getKey()) {
                case Constants.PREF_RUN_CONDITIONS:
                    boolean enabled = (Boolean) o;
                    for (int index = 1; index < mCategoryRunConditions.getPreferenceCount(); ++index) {
                        mCategoryRunConditions.getPreference(index).setEnabled(enabled);
                    }
                    if (enabled) {
                        mRunOnMeteredWifi.setEnabled(mRunOnWifi.isChecked());
                        mWifiSsidWhitelist.setEnabled(mRunOnWifi.isChecked());
                    }
                    break;
                case Constants.PREF_POWER_SOURCE:
                    mPowerSource.setValue(o.toString());
                    preference.setSummary(mPowerSource.getEntry());
                    break;
                case Constants.PREF_RUN_ON_WIFI:
                    mRunOnMeteredWifi.setEnabled((Boolean) o);
                    mWifiSsidWhitelist.setEnabled((Boolean) o);
                    break;
                case Constants.PREF_WIFI_SSID_WHITELIST:
                    String wifiSsidSummary = TextUtils.join(", ", (Set<String>) o);
                    preference.setSummary(TextUtils.isEmpty(wifiSsidSummary) ?
                        getString(R.string.run_on_all_wifi_networks) :
                        getString(R.string.run_on_whitelisted_wifi_networks, wifiSsidSummary)
                    );
                    break;
            }
            mPendingRunConditions = true;
            return true;
        }

        public boolean onSyncthingPreferenceChange(Preference preference, Object o) {
            Splitter splitter = Splitter.on(",").trimResults().omitEmptyStrings();
            switch (preference.getKey()) {
                case "deviceName":
                    Device baselineDevice = mSettingsBuffer.captureDeviceRenameBaseline(mApi.getLocalDevice());
                    if (baselineDevice == null) {
                        return false;
                    }
                    Device localDevice = SettingsBuffer.copyDevice(baselineDevice);
                    localDevice.name = (String) o;
                    mApi.editDevice(baselineDevice, localDevice, new RestApi.OnConfigMutationListener() {
                        @Override
                        public void onSuccess() {
                            mSettingsBuffer.onLocalDeviceRenameSucceeded(localDevice);
                        }

                        @Override
                        public void onError(String message) {
                            Device currentCached = mApi != null ? mApi.getLocalDevice() : null;
                            if (mSettingsBuffer.onLocalDeviceRenameFailed(baselineDevice, currentCached)
                                    && isAdded() && mDeviceName != null
                                    && (mDeviceName.getDialog() == null || !mDeviceName.getDialog().isShowing())) {
                                mDeviceName.setText(mSettingsBuffer.baselineLocalDevice.name);
                            }
                        }
                    });
                    return true;
                case "listenAddresses":
                    mOptions.listenAddresses = Iterables.toArray(splitter.split((String) o), String.class);
                    break;
                case "maxRecvKbps":
                    int maxRecvKbps = 0;
                    try {
                        maxRecvKbps = Integer.parseInt((String) o);
                    } catch (Exception e) {
                        Toast.makeText(getActivity(), getResources().getString(R.string.invalid_integer_value, 0, Integer.MAX_VALUE), Toast.LENGTH_LONG)
                                .show();
                        return false;
                    }
                    mOptions.maxRecvKbps = maxRecvKbps;
                    break;
                case "maxSendKbps":
                    int maxSendKbps = 0;
                    try {
                        maxSendKbps = Integer.parseInt((String) o);
                    } catch (Exception e) {
                        Toast.makeText(getActivity(), getResources().getString(R.string.invalid_integer_value, 0, Integer.MAX_VALUE), Toast.LENGTH_LONG)
                                .show();
                        return false;
                    }
                    mOptions.maxSendKbps = maxSendKbps;
                    break;
                case "natEnabled":
                    mOptions.natEnabled = (boolean) o;
                    break;
                case "localAnnounceEnabled":
                    mOptions.localAnnounceEnabled = (boolean) o;
                    break;
                case "globalAnnounceEnabled":
                    mOptions.globalAnnounceEnabled = (boolean) o;
                    break;
                case "relaysEnabled":
                    mOptions.relaysEnabled = (boolean) o;
                    break;
                case "globalAnnounceServers":
                    mOptions.globalAnnounceServers = Iterables.toArray(splitter.split((String) o), String.class);
                    break;
                case "address":
                    mGui.address = (String) o;
                    break;
                case "urAccepted":
                    mOptions.urAccepted = ((boolean) o)
                            ? mApi.getUrVersionMax()
                            : Options.USAGE_REPORTING_DENIED;
                    break;
                default: throw new InvalidParameterException();
            }

            mSettingsBuffer.markDirty(preference.getKey());
            mPendingSyncthingConfig = true;
            return true;
        }

        @Override
        public void onStop() {
            if (mSyncthingService != null) {
                mNotificationHandler.updatePersistentNotification(mSyncthingService);
                boolean canMutate = mApi != null
                        && mSyncthingService.getCurrentState() != SyncthingService.State.DISABLED;
                boolean hasSyncthingChanges = mPendingSyncthingConfig
                        && canMutate
                        && mApi.hasSettingsChanges(mBaselineGui, mGui, mBaselineOptions, mOptions);
                if (hasSyncthingChanges) {
                    mApi.saveSettings(mBaselineGui, mGui, mBaselineOptions, mOptions, true, null);
                    mPendingSyncthingConfig = false;
                    mSettingsBuffer.clearDirty();
                    mPendingAppRestart = false;
                } else if (mPendingAppRestart) {
                    if (mSyncthingService.getCurrentState() == SyncthingService.State.ACTIVE
                            || mSyncthingService.getCurrentState() == SyncthingService.State.STARTING) {
                        Context context = getActivity();
                        if (context != null) {
                            context.startService(new Intent(context, SyncthingService.class)
                                    .setAction(SyncthingService.ACTION_RESTART));
                        }
                    }
                    mPendingAppRestart = false;
                    mPendingSyncthingConfig = false;
                    mSettingsBuffer.clearDirty();
                } else {
                    mPendingSyncthingConfig = false;
                    mSettingsBuffer.clearDirty();
                }
                if (mPendingRunConditions) {
                    mSyncthingService.evaluateRunConditions();
                    mPendingRunConditions = false;
                }
            }
            super.onStop();
        }

        /**
         * Sends the updated value to {@link RestApi}, and sets it as the summary
         * for EditTextPreference.
         */
        @Override
        public boolean onPreferenceChange(Preference preference, Object o) {
            switch (preference.getKey()) {
                case Constants.PREF_DEBUG_FACILITIES_ENABLED:
                    mPendingAppRestart = true;
                    break;
                case Constants.PREF_ENVIRONMENT_VARIABLES:
                    if (((String) o).matches("^(\\w+=[\\w:/\\.]+)?( \\w+=[\\w:/\\.]+)*$")) {
                        mPendingAppRestart = true;
                    }
                    else {
                        Toast.makeText(getActivity(), R.string.toast_invalid_environment_variables, Toast.LENGTH_SHORT)
                                .show();
                        return false;
                    }
                    break;
                case Constants.PREF_USE_WAKE_LOCK:
                    mPendingAppRestart = true;
                    break;
                case Constants.PREF_USE_TOR:
                    mSocksProxyAddress.setEnabled(!(Boolean) o);
                    mHttpProxyAddress.setEnabled(!(Boolean) o);
                    mPendingAppRestart = true;
                    break;
                case Constants.PREF_SOCKS_PROXY_ADDRESS:
                    if (o.toString().trim().equals(mPreferences.getString(Constants.PREF_SOCKS_PROXY_ADDRESS, "")))
                        return false;
                    if (handleSocksProxyPreferenceChange(preference, o.toString().trim())) {
                        mPendingAppRestart = true;
                    } else {
                        return false;
                    }
                    break;
                case Constants.PREF_HTTP_PROXY_ADDRESS:
                    if (o.toString().trim().equals(mPreferences.getString(Constants.PREF_HTTP_PROXY_ADDRESS, "")))
                        return false;
                    if (handleHttpProxyPreferenceChange(preference, o.toString().trim())) {
                        mPendingAppRestart = true;
                    } else {
                        return false;
                    }
                    break;
                case Constants.PREF_APP_THEME:
                    // Recreate activities with the correct colors
                    TaskStackBuilder.create(getActivity())
                            .addNextIntent(new Intent(getActivity(), MainActivity.class))
                            .addNextIntent(getActivity().getIntent())
                            .startActivities();
                    break;
            }

            return true;
        }

        @Override
        public boolean onPreferenceClick(Preference preference) {
            final Intent intent;
            switch (preference.getKey()) {
                case Constants.PREF_USE_ROOT:
                    if (mUseRoot.isChecked()) {
                        // Only check preference after root was granted.
                        mUseRoot.setChecked(false);
                        new TestRootTask(this).execute();
                    } else {
                        new Thread(() -> Util.fixAppDataPermissions(getActivity())).start();
                        mPendingAppRestart = true;
                    }
                    return true;
                case KEY_EXPORT_CONFIG:
                    Util.getAlertDialogBuilder(getActivity())
                            .setMessage(R.string.dialog_confirm_export)
                            .setPositiveButton(android.R.string.yes, (dialog, which) -> {
                                        if (mSyncthingService != null && mSyncthingService.exportConfig()) {
                                            Toast.makeText(getActivity(),
                                                    getString(R.string.config_export_successful,
                                                    Constants.EXPORT_PATH), Toast.LENGTH_LONG).show();
                                        } else {
                                            Toast.makeText(getActivity(),
                                                    R.string.config_export_failed,
                                                    Toast.LENGTH_LONG).show();
                                        }
                                    })
                            .setNegativeButton(android.R.string.no, null)
                            .show();
                    return true;
                case KEY_IMPORT_CONFIG:
                    Util.getAlertDialogBuilder(getActivity())
                            .setMessage(R.string.dialog_confirm_import)
                            .setPositiveButton(android.R.string.yes, (dialog, which) -> {
                                        final Context appContext = getActivity().getApplicationContext();
                                        if (mSyncthingService == null) {
                                            Toast.makeText(appContext,
                                                    appContext.getString(R.string.config_import_failed,
                                                    Constants.EXPORT_PATH), Toast.LENGTH_LONG).show();
                                            return;
                                        }
                                        mSyncthingService.importConfig(success -> {
                                            if (success) {
                                                Toast.makeText(appContext,
                                                        appContext.getString(R.string.config_imported_successful),
                                                        Toast.LENGTH_SHORT).show();
                                            } else {
                                                Toast.makeText(appContext,
                                                        appContext.getString(R.string.config_import_failed,
                                                        Constants.EXPORT_PATH), Toast.LENGTH_LONG).show();
                                            }
                                        });
                                    })
                            .setNegativeButton(android.R.string.no, null)
                            .show();
                    return true;
                case KEY_OPEN_LOG:
                    if (getActivity() != null) {
                        startActivity(new Intent(getActivity(), LogActivity.class));
                    }
                    return true;
                case KEY_UNDO_IGNORED_DEVICES_FOLDERS:
                    Util.getAlertDialogBuilder(getActivity())
                            .setMessage(R.string.undo_ignored_devices_folders_question)
                            .setPositiveButton(android.R.string.yes, (dialog, which) -> {
                                final Context appContext = getActivity().getApplicationContext();
                                if (mApi == null) {
                                    Toast.makeText(appContext,
                                            appContext.getString(R.string.generic_error)
                                                    + appContext.getString(R.string.syncthing_disabled_title),
                                            Toast.LENGTH_SHORT).show();
                                    return;
                                }
                                mApi.undoIgnoredDevicesAndFolders(new RestApi.OnConfigMutationListener() {
                                    @Override
                                    public void onSuccess() {
                                        Toast.makeText(appContext,
                                                appContext.getString(R.string.undo_ignored_devices_folders_done),
                                                Toast.LENGTH_SHORT).show();
                                    }

                                    @Override
                                    public void onError(String message) {
                                        // User-visible error toast is already shown by RestApi's mutation hook.
                                    }
                                });
                            })
                            .setNegativeButton(android.R.string.no, null)
                            .show();
                    return true;
                case KEY_ST_RESET_DATABASE:
                    intent = new Intent(getActivity(), SyncthingService.class)
                            .setAction(SyncthingService.ACTION_RESET_DATABASE);

                    Util.getAlertDialogBuilder(getActivity())
                            .setTitle(R.string.st_reset_database_title)
                            .setMessage(R.string.st_reset_database_question)
                            .setPositiveButton(android.R.string.ok, (dialogInterface, i) -> {
                                getActivity().startService(intent);
                                Toast.makeText(getActivity(), R.string.st_reset_database_done, Toast.LENGTH_LONG).show();
                            })
                            .setNegativeButton(android.R.string.no, (dialogInterface, i) -> {
                            })
                            .show();
                    return true;
                case KEY_ST_RESET_DELTAS:
                    intent = new Intent(getActivity(), SyncthingService.class)
                            .setAction(SyncthingService.ACTION_RESET_DELTAS);

                    Util.getAlertDialogBuilder(getActivity())
                            .setTitle(R.string.st_reset_deltas_title)
                            .setMessage(R.string.st_reset_deltas_question)
                            .setPositiveButton(android.R.string.ok, (dialogInterface, i) -> {
                                getActivity().startService(intent);
                                Toast.makeText(getActivity(), R.string.st_reset_deltas_done, Toast.LENGTH_LONG).show();
                            })
                            .setNegativeButton(android.R.string.no, (dialogInterface, i) -> {
                            })
                            .show();
                    return true;
                default:
                    return false;
            }
        }

        /**
         * Enables or disables {@link #mUseRoot} preference depending whether root is available.
         */
        private static class TestRootTask extends AsyncTask<Void, Void, Boolean> {
            private WeakReference<SettingsFragment> refSettingsFragment;

            TestRootTask(SettingsFragment context) {
                refSettingsFragment = new WeakReference<>(context);
            }

            @Override
            protected Boolean doInBackground(Void... params) {
                return Shell.SU.available();
            }

            @Override
            protected void onPostExecute(Boolean haveRoot) {
                // Get a reference to the fragment if it is still there.
                SettingsFragment settingsFragment = refSettingsFragment.get();
                if (settingsFragment == null) {
                    return;
                }
                if (haveRoot) {
                    settingsFragment.mPendingAppRestart = true;
                    settingsFragment.mUseRoot.setChecked(true);
                } else {
                    Toast.makeText(settingsFragment.getActivity(), R.string.toast_root_denied, Toast.LENGTH_SHORT)
                            .show();
                }
            }
        }

        /**
         * Handles a new user input for the SOCKS proxy preference.
         * Returns if the changed setting requires a restart.
         */
        private boolean handleSocksProxyPreferenceChange(Preference preference, String newValue) {
            // Valid input is either a proxy address or an empty field to disable the proxy.
            if (newValue.equals("")) {
                preference.setSummary(getString(R.string.do_not_use_proxy) + " " + getString(R.string.generic_example) + ": " + getString(R.string.socks_proxy_address_example));
                return true;
            } else if (newValue.matches("^socks5://.*:\\d{1,5}$")) {
                preference.setSummary(getString(R.string.use_proxy) + " " + newValue);
                return true;
            } else {
                Toast.makeText(getActivity(), R.string.toast_invalid_socks_proxy_address, Toast.LENGTH_SHORT)
                        .show();
                return false;
            }
        }

        /**
         * Handles a new user input for the HTTP(S) proxy preference.
         * Returns if the changed setting requires a restart.
         */
        private boolean handleHttpProxyPreferenceChange(Preference preference, String newValue) {
            // Valid input is either a proxy address or an empty field to disable the proxy.
            if (newValue.equals("")) {
                preference.setSummary(getString(R.string.do_not_use_proxy) + " " + getString(R.string.generic_example) + ": " + getString(R.string.http_proxy_address_example));
                return true;
            } else if (newValue.matches("^http://.*:\\d{1,5}$")) {
                preference.setSummary(getString(R.string.use_proxy) + " " + newValue);
                return true;
            } else {
                Toast.makeText(getActivity(), R.string.toast_invalid_http_proxy_address, Toast.LENGTH_SHORT)
                        .show();
                return false;
            }
        }
    }
}
