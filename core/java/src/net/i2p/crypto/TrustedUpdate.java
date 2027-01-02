package net.i2p.crypto;

import net.i2p.CoreVersion;
import net.i2p.I2PAppContext;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Signature;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.util.Log;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.VersionComparator;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.StringTokenizer;

import java.nio.charset.StandardCharsets;
/**
 * <p>Handles signing and verification of I2P update files.
 * Supports multiple signature types and content formats for secure software distribution.
 *
 * @since 0.8.1
 */
@SuppressWarnings("PMD.CloseResource")
public class TrustedUpdate {
    /** <p>Base64 of the default trusted signing key, zzz's key. */
    private static final String DEFAULT_TRUSTED_KEY = "lT54eq3SH0TWWwQ1wgH6XPelIno7wH7UfiZOpQg-ZuxdNhc4UjjrohKdK" + "Zqfswt1ANPnmOlMewLGBESl7kJB9c5sByz~IOlNyz5BMLRC~R~ZC9QI4W" + "XwUBYW8BhYO2mkvtdOrcy690lDkwzdf5xLxlCBpQlTaLYzQVjVWBcvbCA=";

    /** <p>Bytes in the version field. */
    private static final int VERSION_BYTES = 16;
    /**
     * <p>Bytes preceding the version in an update file: a signature followed by a 16-byte version.
     */
    public static final int HEADER_BYTES = Signature.SIGNATURE_BYTES + VERSION_BYTES;
    /** <p>Config key of the trusted update keys. */
    private static final String PROP_TRUSTED_KEYS = "router.trustedUpdateKeys";

    /** <p>The app context. */
    private final I2PAppContext _context;

    /** <p>The log for update verification. */
    private final Log _log;
    /** <p>The trusted keys, by signing key, named by signer. */
    private final Map<SigningPublicKey, String> _trustedKeys;
    /** <p>The version of the verified update. */
    private String _newVersion;

    /** <p>Key size in base64 bytes (padding + key data, 172). */
    private static final int KEYSIZE_B64_BYTES = 2 + (SigningPublicKey.KEYSIZE_BYTES * 4 / 3);

    /** <p>The built-in trusted keys. */
    private static final Map<String, String> DEFAULT_KEYS = new HashMap<>(4);

    static {
        DEFAULT_KEYS.put(DEFAULT_TRUSTED_KEY, "zzz@mail.i2p");
    }

    /**
     * <p>Trusted update verifier using the default global context.
     */
    public TrustedUpdate() {
        this(I2PAppContext.getGlobalContext());
    }

    /**
     * <p>Trusted update verifier using the given context.
     *
     * @param context An instance of <code>I2PAppContext</code>.
     */
    public TrustedUpdate(I2PAppContext context) {
        _context = context;
        _log = _context.logManager().getLog(TrustedUpdate.class);
        _trustedKeys = new HashMap<>(4);

        String propertyTrustedKeys = context.getProperty(PROP_TRUSTED_KEYS);

        if ((propertyTrustedKeys != null) && (!propertyTrustedKeys.isEmpty())) {
            StringTokenizer propertyTrustedKeysTokens = new StringTokenizer(propertyTrustedKeys, ",\r\n");

            while (propertyTrustedKeysTokens.hasMoreTokens()) {
                // If a key from the defaults, use the same name
                String key = propertyTrustedKeysTokens.nextToken().trim();
                String name = DEFAULT_KEYS.get(key);
                if (name == null) name = "";
                addKey(key, name);
            }
        } else {
            for (Map.Entry<String, String> e : DEFAULT_KEYS.entrySet()) {
                addKey(e.getKey(), e.getValue());
            }
        }
        if (_log.shouldDebug()) _log.debug("TrustedUpdate created, trusting " + _trustedKeys.size() + " keys.");
    }

    /**
     * <p>Returns the signing keys whose releases this router accepts, in an unmodifiable view.
     * @return the trusted signing public keys, each mapped to its owner name,
     *         which may be empty when the key was supplied without one
     * @since 0.9.8, public since 0.9.14.1
     */
    public Map<SigningPublicKey, String> getKeys() {
        return Collections.unmodifiableMap(_trustedKeys);
    }

    /**
     * <p>Duplicate keys or names rejected,
     * except that duplicate empty names are allowed.
     *
     * @param key 172 character base64 string
     * @param name non-null but "" ok
     * @return true if successful
     * @since 0.7.12
     */
    public final boolean addKey(String key, String name) {
        if (_log.shouldDebug()) {
            _log.debug("Adding a trusted update key -> Name: " + name +
                       " * Key: " + Log.bounded(key, 12));
        }
        SigningPublicKey signingPublicKey = new SigningPublicKey();
        try {
            // fromBase64() will throw a DFE if length is not right
            signingPublicKey.fromBase64(key);
        } catch (DataFormatException dfe) {
            _log.error("Invalid signing key for " + name + " -> Not added" +
                       " * Key: " + Log.bounded(key, 12), dfe);
            return false;
        }
        String oldName = _trustedKeys.get(signingPublicKey);
        // already there?
        if (name.equals(oldName)) return true;
        if (oldName != null && !oldName.isEmpty()) {
            _log.error("Trusted update key already stored -> Under another name: " + oldName +
                       " * Key: " + Log.bounded(key, 12));
            return false;
        }
        if ((!name.isEmpty()) && _trustedKeys.containsValue(name)) {
            _log.error(Log.packRow("Key mismatch for " + name +
                                   " -> A different key is already stored under that name",
                                   "Key: " + Log.bounded(key, 12)));
            return false;
        }
        _trustedKeys.put(signingPublicKey, name);
        return true;
    }

    /**
     * <p>Do we know about the following key?
     *
     * @param key the base64 signing key to look up; any other length returns false
     * @return true if the key is trusted
     * @since 0.7.12
     */
    public boolean haveKey(String key) {
        if (key.length() != KEYSIZE_B64_BYTES) return false;
        SigningPublicKey signingPublicKey = new SigningPublicKey();
        try {
            signingPublicKey.fromBase64(key);
        } catch (DataFormatException dfe) {
            return false;
        }
        return _trustedKeys.containsKey(signingPublicKey);
    }

    /**
     * <p>Parses command line arguments when this class is used from the command
     * line.
     * Exits 1 on failure so this can be used in scripts.
     *
     * @param args Command line parameters.
     */
    public static void main(String[] args) {
        boolean ok = false;
        try {
            if ("keygen".equals(args[0])) {
                ok = genKeysCLI(args[1], args[2]);
            } else if ("showversion".equals(args[0])) {
                ok = showVersionCLI(args[1]);
            } else if ("sign".equals(args[0])) {
                ok = signCLI(args[1], args[2], args[3], args[4]);
            } else if ("verifysig".equals(args[0])) {
                ok = verifySigCLI(args[1]);
            } else if ("verifyupdate".equals(args[0])) {
                ok = verifyUpdateCLI(args[1]);
            } else if ("verifyversion".equals(args[0])) {
                ok = verifyVersionCLI(args[1]);
            } else {
                showUsageCLI();
            }
        } catch (ArrayIndexOutOfBoundsException aioobe) {
            showUsageCLI();
        }
        if (!ok) System.exit(1);
    }

    /**
     * <p>Checks if the given version is newer than the given current version.
     *
     * @param currentVersion The current version.
     * @param newVersion     The version to test.
     *
     * @return <code>true</code> if the given version is newer than the current
     *         version, otherwise <code>false</code>.
     */
    public static final boolean needsUpdate(String currentVersion, String newVersion) {
        return VersionComparator.comp(currentVersion, newVersion) < 0;
    }

    /**
     * <p>Generate signing key pair files via CLI.
     *
     * @param publicKeyFile path of the public key file to create, not
     *                      overwritten if it exists
     * @param privateKeyFile path of the private key file to create, not
     *                       overwritten if it exists
     * @return true if key files were generated successfully
     */
    private static final boolean genKeysCLI(String publicKeyFile, String privateKeyFile) {
        File pubFile = new File(publicKeyFile);
        File privFile = new File(privateKeyFile);
        if (pubFile.exists()) {
            System.out.println("Error: Not overwriting file " + publicKeyFile);
            return false;
        }
        if (privFile.exists()) {
            System.out.println("Error: Not overwriting file " + privateKeyFile);
            return false;
        }
        I2PAppContext context = I2PAppContext.getGlobalContext();
        try {
            Object[] signingKeypair = context.keyGenerator().generateSigningKeypair();
            SigningPublicKey signingPublicKey = (SigningPublicKey) signingKeypair[0];
            SigningPrivateKey signingPrivateKey = (SigningPrivateKey) signingKeypair[1];

            try (FileOutputStream pubOut = new SecureFileOutputStream(pubFile)) {
                signingPublicKey.writeBytes(pubOut);
            }

            try (FileOutputStream privOut = new SecureFileOutputStream(privFile)) {
                signingPrivateKey.writeBytes(privOut);
            }

            System.out.println("\r\nPrivate key written to: " + privateKeyFile);
            System.out.println("Public key written to: " + publicKeyFile);
            System.out.println("\r\nPublic key: " + signingPublicKey.toBase64() + "\r\n");
        } catch (IOException e) {
            System.err.println("Error writing keys:");
            e.printStackTrace();
            return false;
        } catch (DataFormatException e) {
            System.err.println("Error writing keys:");
            e.printStackTrace();
            return false;
        }
        return true;
    }

    /** <p>Shows the command line usage. */
    private static final void showUsageCLI() {
        System.err.println("Usage: TrustedUpdate keygen        publicKeyFile privateKeyFile");
        System.err.println("       TrustedUpdate showversion   signedFile");
        System.err.println("       TrustedUpdate sign          inputFile signedFile privateKeyFile version");
        System.err.println("       TrustedUpdate verifysig     signedFile");
        System.err.println("       TrustedUpdate verifyupdate  signedFile");
        System.err.println("       TrustedUpdate verifyversion signedFile");
    }

    /**
     * <p>Display version string from a signed file via CLI.
     *
     * @param signedFile path of the signed file to read the version from
     * @return true if version string was extracted from the file
     */
    private static final boolean showVersionCLI(String signedFile) {
        String versionString = getVersionString(new File(signedFile));

        if (versionString.isEmpty()) System.out.println("No version string found in file '" + signedFile + "'");
        else System.out.println("Version: " + versionString);
        return !versionString.isEmpty();
    }

    /**
     * <p>Sign an input file via CLI.
     *
     * @param inputFile path of the file to sign
     * @param signedFile path of the signed output file to write
     * @param privateKeyFile path of the signing private key file to read
     * @param version version string to embed in the signed file
     * @return true if the file was signed successfully
     */
    private static final boolean signCLI(String inputFile, String signedFile, String privateKeyFile, String version) {
        Signature signature = new TrustedUpdate().sign(inputFile, signedFile, privateKeyFile, version);

        if (signature != null) System.out.println("Input file '" + inputFile + "' signed and written to '" + signedFile + "'");
        else System.out.println("Error signing input file '" + inputFile + "'");
        return signature != null;
    }

    /**
     * <p>Verify signature on a signed file via CLI.
     *
     * @param signedFile path of the signed file whose signature is checked
     * @return true if the signature is valid
     */
    private static final boolean verifySigCLI(String signedFile) {
        boolean isValidSignature = new TrustedUpdate().verify(new File(signedFile));

        if (isValidSignature) System.out.println("Signature VALID");
        else System.out.println("Signature INVALID");
        return isValidSignature;
    }

    /**
     * <p>Check whether a signed file is a newer version via CLI.
     *
     * @param signedFile path of the signed file whose version is compared with
     *                   the running CoreVersion
     * @return true if the signed file is a newer version
     */
    private static final boolean verifyUpdateCLI(String signedFile) {
        boolean isUpdate = new TrustedUpdate().isUpdatedVersion(CoreVersion.VERSION, new File(signedFile));

        if (isUpdate) System.out.println("File version is newer than current version.");
        else System.out.println("File version is older than or equal to current version.");

        return isUpdate;
    }

    /**
     * <p>True if there's no version mismatch.
     *
     * @param signedFile path of the signed file whose header and zip comment
     *                   versions are compared
     * @return true if there's no version mismatch
     * @since 0.8.8
     */
    private static final boolean verifyVersionCLI(String signedFile) {
        TrustedUpdate tu = new TrustedUpdate();
        File file = new File(signedFile);
        // ignore result, just used to read in version
        tu.isUpdatedVersion("0", file);

        boolean isMatch = tu.verifyVersionMatch(file);
        if (isMatch) System.out.println("Version verified");
        else System.out.println("Version mismatch, header version does not match zip comment version");

        return isMatch;
    }

    /**
     * <p>Fetches the trusted keys for the current instance.
     * We could sort it but don't bother.
     *
     * @return A <code>String</code> containing the trusted keys,
     *         delimited by CR LF line breaks.
     */
    public String getTrustedKeysString() {
        StringBuilder buf = new StringBuilder(1024);
        for (SigningPublicKey spk : _trustedKeys.keySet()) {
            // If something already buffered, first add line break.
            if (buf.length() > 0) buf.append("\r\n");
            buf.append(spk.toBase64());
        }

        return buf.toString();
    }

    /**
     * <p>Reads the version string from a signed update file.
     *
     * @param signedFile A signed update file.
     *
     * @return The version string read, or an empty string if no version string
     *         is present.
     */
    public static String getVersionString(File signedFile) {
        try (FileInputStream fileInputStream = new FileInputStream(signedFile)) {
            DataHelper.skip(fileInputStream, Signature.SIGNATURE_BYTES);
            byte[] data = new byte[VERSION_BYTES];
            int bytesRead = DataHelper.read(fileInputStream, data);

            if (bytesRead != VERSION_BYTES) {
                return "";
            }

            for (int i = 0; i < VERSION_BYTES; i++) if (data[i] == 0x00) {
                    return new String(data, 0, i, StandardCharsets.UTF_8);
                }

            return new String(data, StandardCharsets.UTF_8);
        } catch (IOException ioe) {
            return "";
        }
    }

    /**
     * <p>Reads the version string from an input stream.
     *
     * @param inputStream containing at least 56 bytes
     *
     * @return The version string read, or an empty string if no version string
     * is present.
     *
     * @since 0.7.12
     */
    public static String getVersionString(InputStream inputStream) {
        try {
            DataHelper.skip(inputStream, Signature.SIGNATURE_BYTES);
            byte[] data = new byte[VERSION_BYTES];
            int bytesRead = DataHelper.read(inputStream, data);

            if (bytesRead != VERSION_BYTES) {
                return "";
            }

            for (int i = 0; i < VERSION_BYTES; i++) if (data[i] == 0x00) {
                    return new String(data, 0, i, StandardCharsets.UTF_8);
                }

            return new String(data, StandardCharsets.UTF_8);
        } catch (IOException ioe) {
            return "";
        } finally {
            if (inputStream != null) try {
                    inputStream.close();
                } catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Version in the .sud file, valid only after calling {@link #migrateVerified}.
     *
     * @return the new version string
     */
    public String newVersion() {
        return _newVersion;
    }

    /**
     * <p>Verifies that the version of the given signed update file is newer than
     * <code>currentVersion</code>.
     *
     * @param currentVersion The current version to check against.
     * @param signedFile     The signed update file.
     *
     * @return <code>true</code> if the signed update file's version is newer
     *         than the current version, otherwise <code>false</code>.
     */
    public boolean isUpdatedVersion(String currentVersion, File signedFile) {
        _newVersion = getVersionString(signedFile);
        return needsUpdate(currentVersion, _newVersion);
    }

    /**
     * <p>Verifies the signature of a signed update file, and if it's valid and the
     * file's version is newer than the given current version, migrates the data
     * out of <code>signedFile</code> and into <code>outputFile</code>.
     * <p>
     * As of 0.8.8, the embedded file must be a zip file with
     * a standard zip header and a UTF-8 zip file comment
     * matching the version in the sud header. This prevents spoofing the version,
     * since the sud signature does NOT cover the version in the header.
     * (We do this for sud/su2 files but not plugin xpi2p files -
     * don't use this method for plugin files).
     *
     * @param currentVersion The current version to check against.
     * @param signedFile     A signed update file.
     * @param outputFile     The file to write the verified data to.
     *
     * @return <code>null</code> if the signature and version were valid and the
     * data was moved, and an error <code>String</code> otherwise.
     */
    public String migrateVerified(String currentVersion, File signedFile, File outputFile) {
        if (!signedFile.exists()) return "File not found: " + signedFile.getAbsolutePath();
        if (!isUpdatedVersion(currentVersion, signedFile)) {
            if (_newVersion.isEmpty()) return "Truncated or corrupt file: " + signedFile.getAbsolutePath();
            else return "Downloaded version is not greater than current version";
        }

        if (!verifyVersionMatch(signedFile)) return "Update file invalid - signed version mismatch";

        if (!verify(signedFile)) return "Unknown signing key or corrupt file";

        return migrateFile(signedFile, outputFile);
    }

    /**
     * <p>Verify the version in the sud header matches the version in the zip comment
     * (and that the embedded file is a zip file at all)
     * {@link #isUpdatedVersion(String, File)} must be called first to set _newVersion.
     *
     * @param signedFile the signed update file, its zip comment is compared
     *                   against the version read earlier
     *
     * @return true if matches
     *
     * @since 0.8.8
     */
    @SuppressWarnings("deprecation")
    private boolean verifyVersionMatch(File signedFile) {
        try {
            String zipComment = net.i2p.util.ZipFileComment.getComment(signedFile, VERSION_BYTES, HEADER_BYTES);
            return zipComment.equals(_newVersion);
        } catch (IOException ioe) { /* ignored */ }
        return false;
    }

    /**
     * <p>Extract the file. Skips and ignores the signature and version. No verification.
     *
     * @param signedFile     A signed update file.
     * @param outputFile     The file to write the verified data to.
     *
     * @return <code>null</code> if the
     *         data was moved, and an error <code>String</code> otherwise.
     *
     * @since 0.7.12
     */
    public String migrateFile(File signedFile, File outputFile) {
        if (!signedFile.exists()) return "File not found: " + signedFile.getAbsolutePath();

try (FileInputStream fileInputStream = new FileInputStream(signedFile);
             FileOutputStream fileOutputStream = new FileOutputStream(outputFile)) {

            DataHelper.skip(fileInputStream, HEADER_BYTES);
            DataHelper.copy(fileInputStream, fileOutputStream);
        } catch (IOException ioe) {
            // probably permissions or disk full, so bring the message out to the console
            return "Error copying update: " + ioe;
        }

        return null;
    }

    /**
     * <p>Uses the given private key to sign the given input file along with its
     * version string using DSA. The output will be a signed update file where
     * the first 40 bytes are the resulting DSA signature, the next 16 bytes are
     * the input file's version string encoded in UTF-8 (padded with trailing
     * <code>0h</code> characters if necessary), and the remaining bytes are the
     * raw bytes of the input file.
     *
     * @param inputFile      The file to be signed.
     * @param signedFile     The signed update file to write.
     * @param privateKeyFile The name of the file containing the private key to
     *                       sign <code>inputFile</code> with.
     *
     * @param version        The version string of the input file. If this is
     *                       longer than 16 characters it will be truncated.
     *
     * @return An instance of {@link net.i2p.data.Signature}, or
     *         <code>null</code> if there was an error.
     */
    public Signature sign(String inputFile, String signedFile, String privateKeyFile, String version) {
        SigningPrivateKey signingPrivateKey = new SigningPrivateKey();

        try (FileInputStream fileInputStream = new FileInputStream(privateKeyFile)) {
            signingPrivateKey.readBytes(fileInputStream);
        } catch (IOException ioe) {
            if (_log.shouldWarn())
                _log.warn("Reading signing key failed -> Returning no signature" +
                          "\n* File: " + privateKeyFile + Log.errorWords(ioe));

            return null;
        } catch (DataFormatException dfe) {
            if (_log.shouldWarn())
                _log.warn("Reading signing key failed -> Returning no signature" +
                          "\n* File: " + privateKeyFile + Log.errorWords(dfe));

            return null;
        }

        return sign(inputFile, signedFile, signingPrivateKey, version);
    }

    /**
     * <p>Uses the given {@link net.i2p.data.SigningPrivateKey} to sign the given
     * input file along with its version string using DSA. The output will be a
     * signed update file where the first 40 bytes are the resulting DSA
     * signature, the next 16 bytes are the input file's version string encoded
     * in UTF-8 (padded with trailing <code>0h</code> characters if necessary),
     * and the remaining bytes are the raw bytes of the input file.
     *
     * @param inputFile         The file to be signed.
     * @param signedFile        The signed update file to write.
     * @param signingPrivateKey An instance of <code>SigningPrivateKey</code>
     *                          to sign <code>inputFile</code> with.
     *
     * @param version           The version string of the input file. If this is
     *                          longer than 16 characters it will be truncated.
     *
     * @return An instance of {@link net.i2p.data.Signature}, or
     *         <code>null</code> if there was an error.
     */
    public Signature sign(String inputFile, String signedFile, SigningPrivateKey signingPrivateKey, String version) {
        byte[] versionHeader = {
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00
        };
        byte[] versionRawBytes = null;

        if (version.length() > VERSION_BYTES) version = version.substring(0, VERSION_BYTES);

        versionRawBytes = version.getBytes(StandardCharsets.UTF_8);

        System.arraycopy(versionRawBytes, 0, versionHeader, 0, versionRawBytes.length);

        Signature signature = null;

        try (FileInputStream sigInput = new FileInputStream(inputFile);
             SequenceInputStream bytesToSignInputStream = new SequenceInputStream(new ByteArrayInputStream(versionHeader), sigInput)) {
            signature = _context.dsa().sign(bytesToSignInputStream, signingPrivateKey);

        } catch (IOException e) {
            if (_log.shouldError()) _log.error("Error signing", e);

            return null;
        }

        // sign() reports failure by returning null - a null key, or an I/O error
        // part-way through hashing the stream - so the write below would throw
        // NullPointerException out of a method documented to return null on error.
        if (signature == null) {
            if (_log.shouldError())
                _log.error("Signing failed -> No signature produced for " + inputFile);

            return null;
        }

        try (FileOutputStream fileOutputStream = new FileOutputStream(signedFile);
             FileInputStream copyInput = new FileInputStream(inputFile)) {
            fileOutputStream.write(signature.getData());
            fileOutputStream.write(versionHeader);
            DataHelper.copy(copyInput, fileOutputStream);
        } catch (IOException ioe) {
            if (_log.shouldWarn()) _log.log(Log.WARN, "Error writing signed file " + signedFile, ioe);

            return null;
        }

        return signature;
    }

    /**
     * <p>Verifies the DSA signature of a signed update file.
     *
     * @param signedFile The signed update file to check.
     *
     * @return <code>true</code> if the file has a valid signature, otherwise
     *         <code>false</code>.
     */
    public boolean verify(File signedFile) {
        for (SigningPublicKey signingPublicKey : _trustedKeys.keySet()) {
            boolean isValidSignature = verify(signedFile, signingPublicKey);
            if (isValidSignature) return true;
        }

        if (_log.shouldWarn()) _log.warn("None of the keys match");

        return false;
    }

    /**
     * <p>Verifies the DSA signature of a signed update file.
     *
     * @param signedFile The signed update file to check.
     *
     * @return signer (could be empty string) or null if invalid
     * @since 0.7.12
     */
    public String verifyAndGetSigner(File signedFile) {
        for (Map.Entry<SigningPublicKey, String> e : _trustedKeys.entrySet()) {
            SigningPublicKey signingPublicKey = e.getKey();
            boolean isValidSignature = verify(signedFile, signingPublicKey);
            if (isValidSignature) return e.getValue();
        }
        return null;
    }

    /**
     * <p>Verifies the DSA signature of a signed update file.
     *
     * @param signedFile    The signed update file to check.
     * @param publicKeyFile A file containing the public key to use for
     *                      verification.
     *
     * @return <code>true</code> if the file has a valid signature, otherwise
     *         <code>false</code>.
     */
    public boolean verify(String signedFile, String publicKeyFile) {
        SigningPublicKey signingPublicKey = new SigningPublicKey();

        try (FileInputStream keyStream = new FileInputStream(publicKeyFile)) {
            signingPublicKey.readBytes(keyStream);
        } catch (IOException ioe) {
            if (_log.shouldWarn())
                _log.warn("Reading public key failed -> Verification fails" +
                          "\n* File: " + publicKeyFile + Log.errorWords(ioe));
            return false;
        } catch (DataFormatException dfe) {
            if (_log.shouldWarn())
                _log.warn("Reading public key failed -> Verification fails" +
                          "\n* File: " + publicKeyFile + Log.errorWords(dfe));
            return false;
        }

        return verify(new File(signedFile), signingPublicKey);
    }

    /**
     * <p>Verifies the DSA signature of a signed update file.
     *
     * @param signedFile       The signed update file to check.
     * @param signingPublicKey An instance of
     *                         {@link net.i2p.data.SigningPublicKey} to use for
     *                         verification.
     *
     * @return <code>true</code> if the file has a valid signature, otherwise
     *         <code>false</code>.
     */
    public boolean verify(File signedFile, SigningPublicKey signingPublicKey) {
        try (FileInputStream fileInputStream = new FileInputStream(signedFile)) {
            Signature signature = new Signature();

            signature.readBytes(fileInputStream);

            return _context.dsa().verifySignature(signature, fileInputStream, signingPublicKey);
        } catch (IOException ioe) {
            if (_log.shouldWarn())
                _log.warn("Reading signature file failed -> Verification fails" +
                          "\n* File: " + signedFile + Log.errorWords(ioe));

            return false;
        } catch (DataFormatException dfe) {
            if (_log.shouldError()) _log.error("Error reading the signature", dfe);

            return false;
        }
    }
}
