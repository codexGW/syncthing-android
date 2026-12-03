package com.nutomic.syncthingandroid.util;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import com.nutomic.syncthingandroid.service.ConfigBackupManager;
import com.nutomic.syncthingandroid.service.Constants;
import com.nutomic.syncthingandroid.service.SyncthingRunnable;

import org.mindrot.jbcrypt.BCrypt;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import java.io.File;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

import javax.inject.Inject;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

/**
 * Provides direct access to the config.xml file in the file system.
 *
 * This class should only be used if the syncthing API is not available (usually during startup).
 */
public class ConfigXml {

    public class OpenConfigException extends RuntimeException {
    }

    private static final String TAG = "ConfigXml";
    private static final String DEVICE_ID_REGEX = "^([A-Z0-9]{7}-){7}[A-Z0-9]{7}$";

    private final Context mContext;
    @Inject SharedPreferences mPreferences;

    private final File mConfigFile;

    private Document mConfig;

    public ConfigXml(Context context) throws OpenConfigException {
        mContext = context;
        if (ConfigBackupManager.recoverInterruptedImport(mContext.getFilesDir())
                == ConfigBackupManager.RecoveryResult.FAILED) {
            Log.e(TAG, "Interrupted config import recovery failed; blocking startup");
            throw new OpenConfigException();
        }
        mConfigFile = Constants.getConfigFile(mContext);
        boolean isFirstStart = !mConfigFile.exists();
        if (isFirstStart) {
            Log.i(TAG, "App started for the first time. Generating keys and config.");
            new SyncthingRunnable(context, SyncthingRunnable.Command.generate).run();
        }

        readConfig();

        if (isFirstStart) {
            boolean changed = false;

            Log.i(TAG, "Starting syncthing to retrieve local device id.");
            String logOutput = new SyncthingRunnable(context, SyncthingRunnable.Command.deviceid).run(true);
            String localDeviceID = extractDeviceId(logOutput);
            // Verify local device ID is correctly formatted.
            if (localDeviceID.matches(DEVICE_ID_REGEX)) {
                changed = changeLocalDeviceName(localDeviceID) || changed;
            }

            // Save changes if we made any.
            if (changed) {
                saveChanges();
            }
        }
    }

    private void readConfig() {
        if (!mConfigFile.canRead() && !Util.fixAppDataPermissions(mContext)) {
            throw new OpenConfigException();
        }
        try {
            DocumentBuilder db = DocumentBuilderFactory.newInstance().newDocumentBuilder();
            Log.d(TAG, "Trying to read '" + mConfigFile + "'");
            mConfig = db.parse(mConfigFile);
        } catch (SAXException | ParserConfigurationException | IOException e) {
            Log.w(TAG, "Cannot read '" + mConfigFile + "'", e);
            throw new OpenConfigException();
        }
        Log.i(TAG, "Loaded Syncthing config file");
    }

    static String extractDeviceId(String logOutput) {
        if (logOutput == null) {
            return "";
        }
        String trimmedAll = logOutput.trim();
        if (trimmedAll.matches(DEVICE_ID_REGEX)) {
            return trimmedAll;
        }
        for (String line : logOutput.split("\\r?\\n")) {
            String trimmedLine = line.trim();
            if (trimmedLine.matches(DEVICE_ID_REGEX)) {
                return trimmedLine;
            }
        }
        return trimmedAll;
    }

    public URL getWebGuiUrl() {
        String urlProtocol = Constants.osSupportsTLS12() ? "https" : "http";
        try {
            Element gui = getGuiElement();
            Element address = gui != null ? getDirectChildElement(gui, "address") : null;
            if (address == null) {
                throw new RuntimeException("Missing <address> element in <gui>");
            }
            return new URL(urlProtocol + "://" + address.getTextContent());
        } catch (MalformedURLException e) {
            throw new RuntimeException("Failed to parse web interface URL", e);
        }
    }

    public String getApiKey() {
        Element gui = getGuiElement();
        Element apikey = gui != null ? getDirectChildElement(gui, "apikey") : null;
        return apikey != null ? apikey.getTextContent() : "";
    }

    public String getUserName() {
        Element gui = getGuiElement();
        Element user = gui != null ? getDirectChildElement(gui, "user") : null;
        return user != null ? user.getTextContent() : "";
    }

    /**
     * Updates the config file.
     *
     * Sets ignorePerms flag to true and hashers to 1 on every top-level folder
     * (leaving defaults/folder untouched), force enables TLS, and sets the
     * username/password.
     */
    @SuppressWarnings("SdCardPath")
    public void updateIfNeeded() {
        if (updateConfigDocument(mConfig, Constants.osSupportsTLS12())) {
            saveChanges();
        }
    }

    /**
     * Pure-Java helper that applies wrapper updates directly to the parsed config DOM.
     * Only direct {@code <configuration>/<folder>} children are mutated so Syncthing v2's
     * {@code <defaults><folder .../></defaults>} template stays untouched.
     */
    static boolean updateConfigDocument(Document config, boolean forceHttps) {
        if (config == null || config.getDocumentElement() == null) {
            return false;
        }
        Element root = config.getDocumentElement();
        boolean changed = false;

        /* Perform one-time migration tasks on syncthing's config file when coming from an older config version. */
        changed = migrateSyncthingOptions(root) || changed;

        /* Section - direct top-level folders only (never descend into <defaults>) */
        for (Element r : getDirectChildElements(root, "folder")) {
            // Set ignorePerms attribute.
            if (!r.hasAttribute("ignorePerms") ||
                    !Boolean.parseBoolean(r.getAttribute("ignorePerms"))) {
                r.setAttribute("ignorePerms", Boolean.toString(true));
                changed = true;
            }

            // Set 'hashers' (see https://github.com/syncthing/syncthing-android/issues/384) on the
            // given folder.
            changed = setDirectConfigElement(config, r, "hashers", "1") || changed;
        }

        /* Section - GUI */
        Element gui = getDirectChildElement(root, "gui");
        if (gui != null) {
            // Platform-specific: Force REST API and Web UI access to use TLS 1.2 or not.
            if (!gui.hasAttribute("tls") ||
                    Boolean.parseBoolean(gui.getAttribute("tls")) != forceHttps) {
                gui.setAttribute("tls", forceHttps ? "true" : "false");
                changed = true;
            }

            // Set user to "syncthing"
            changed = setDirectConfigElement(config, gui, "user", "syncthing") || changed;

            // Set password to the API key
            Element apikeyElem = getDirectChildElement(gui, "apikey");
            String apikey = apikeyElem != null ? apikeyElem.getTextContent() : null;
            if (apikey != null && !apikey.isEmpty()) {
                Element password = getDirectChildElement(gui, "password");
                if (password == null) {
                    password = config.createElement("password");
                    gui.appendChild(password);
                }
                String pw = password.getTextContent();
                boolean passwordOk;
                try {
                    passwordOk = pw != null && !pw.isEmpty() && BCrypt.checkpw(apikey, pw);
                } catch (IllegalArgumentException e) {
                    passwordOk = false;
                }
                if (!passwordOk) {
                    password.setTextContent(BCrypt.hashpw(apikey, BCrypt.gensalt(4)));
                    changed = true;
                }
            }
        }

        /* Section - options */
        Element options = getDirectChildElement(root, "options");
        if (options != null) {
            /* Dismiss "fsWatcherNotification" according to https://github.com/syncthing/syncthing-android/pull/1051 */
            NodeList childNodes = options.getChildNodes();
            for (int i = 0; i < childNodes.getLength(); i++) {
                Node node = childNodes.item(i);
                if (node.getNodeType() == Node.ELEMENT_NODE
                        && "unackedNotificationID".equals(node.getNodeName())
                        && "fsWatcherNotification".equals(node.getTextContent())) {
                    options.removeChild(node);
                    changed = true;
                    break;
                }
            }
        }

        return changed;
    }

    /**
     * Updates syncthing options to a version specific target setting in the config file.
     *
     * Used for one-time config migration from a lower syncthing version to the current version.
     * Enables filesystem watcher on direct top-level folders only.
     * Returns if changes to the config have been made.
     */
    private static boolean migrateSyncthingOptions(Element root) {
        String versionAttr = root.getAttribute("version");
        if (versionAttr == null || versionAttr.isEmpty()) {
            return false;
        }
        int iConfigVersion;
        try {
            iConfigVersion = Integer.parseInt(versionAttr.trim());
        } catch (NumberFormatException e) {
            return false;
        }
        int iOldConfigVersion = iConfigVersion;

        /* Check if we have to do manual migration from version X to Y */
        if (iConfigVersion == 27) {
            /* fsWatcher transition - https://github.com/syncthing/syncthing/issues/4882 */
            for (Element r : getDirectChildElements(root, "folder")) {
                // Enable "fsWatcherEnabled" attribute and set default delay.
                r.setAttribute("fsWatcherEnabled", "true");
                r.setAttribute("fsWatcherDelayS", "10");
            }

            /**
             * Set config version to 28 after manual config migration
             * This prevents "unackedNotificationID" getting populated
             * with the fsWatcher GUI notification.
             */
            iConfigVersion = 28;
        }

        if (iConfigVersion != iOldConfigVersion) {
            root.setAttribute("version", Integer.toString(iConfigVersion));
            return true;
        } else {
            return false;
        }
    }

    private static List<Element> getDirectChildElements(Element parent, String tagName) {
        List<Element> result = new ArrayList<>();
        if (parent == null) {
            return result;
        }
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE && tagName.equals(node.getNodeName())) {
                result.add((Element) node);
            }
        }
        return result;
    }

    private static Element getDirectChildElement(Element parent, String tagName) {
        if (parent == null) {
            return null;
        }
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE && tagName.equals(node.getNodeName())) {
                return (Element) node;
            }
        }
        return null;
    }

    private static boolean setDirectConfigElement(Document config, Element parent, String tagName, String textContent) {
        Element element = getDirectChildElement(parent, tagName);
        if (element == null) {
            element = config.createElement(tagName);
            parent.appendChild(element);
        }
        if (!textContent.equals(element.getTextContent())) {
            element.setTextContent(textContent);
            return true;
        }
        return false;
    }

    private Element getGuiElement() {
        return getDirectChildElement(mConfig.getDocumentElement(), "gui");
    }

    /**
     * Set device model name as device name for Syncthing.
     *
     * We need to iterate through XML nodes manually, as mConfig.getDocumentElement() will also
     * return nested elements inside folder element. We have to check that we only rename the
     * device corresponding to the local device ID.
     * Returns if changes to the config have been made.
     */
    private boolean changeLocalDeviceName(String localDeviceID) {
        for (Element device : getDirectChildElements(mConfig.getDocumentElement(), "device")) {
            if (localDeviceID.equals(device.getAttribute("id"))) {
                Log.i(TAG, "changeLocalDeviceName: Rename device ID " + localDeviceID + " to " + Build.MODEL);
                device.setAttribute("name", Build.MODEL);
                return true;
            }
        }
        return false;
    }

    /**
     * Writes updated mConfig back to file.
     */
    private void saveChanges() {
        if (!mConfigFile.canWrite() && !Util.fixAppDataPermissions(mContext)) {
            Log.w(TAG, "Failed to save updated config. Cannot change the owner of the config file.");
            return;
        }

        Log.i(TAG, "Writing updated config file");
        File mConfigTempFile = Constants.getConfigTempFile(mContext);
        try {
            TransformerFactory transformerFactory = TransformerFactory.newInstance();
            Transformer transformer = transformerFactory.newTransformer();
            DOMSource domSource = new DOMSource(mConfig);
            StreamResult streamResult = new StreamResult(mConfigTempFile);
            transformer.transform(domSource, streamResult);
        } catch (TransformerException e) {
            Log.w(TAG, "Failed to save temporary config file", e);
            return;
        }
        try {
            mConfigTempFile.renameTo(mConfigFile);
        } catch (Exception e) {
            Log.w(TAG, "Failed to rename temporary config file to original file");
        }
    }
}
