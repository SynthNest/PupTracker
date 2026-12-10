import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

/**
 * Signs relay updates (2.13): PupRelay only installs an update whose manifest carries a signature from this key, so
 * nobody else can put code on relay computers, not even someone who got into the GitHub account. Not shipped.
 *
 *   java UpdateSigner.java keygen F:\PupTracker-keys\relay-update.key   (once; prints the public key for PupRelay.java)
 *   java UpdateSigner.java sign F:\PupTracker-keys\relay-update.key relay-latest.txt   (writes relay-latest.txt.sig)
 *   java UpdateSigner.java public F:\PupTracker-keys\relay-update.key
 *
 * The key file is the private key (PKCS#8, base64). Keep it next to the app's signing key, back it up, never commit it.
 */
public class UpdateSigner {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) { System.err.println("keygen|public|sign KEYFILE [FILE]"); System.exit(2); }
        File keyFile = new File(args[1]);
        switch (args[0]) {
            case "keygen": {
                if (keyFile.exists()) { System.err.println(keyFile + " exists already: not replacing a signing key."); System.exit(1); }
                KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                Files.write(keyFile.toPath(), (Base64.getEncoder().encodeToString(kp.getPrivate().getEncoded()) + "\n").getBytes(StandardCharsets.US_ASCII));
                System.out.println(Base64.getEncoder().encodeToString(kp.getPublic().getEncoded()));
                break;
            }
            case "public": {
                PrivateKey k = load(keyFile);
                // An Ed25519 PKCS#8 key holds the 32-byte seed; the public key is derived by signing nothing useful.
                java.security.interfaces.EdECPrivateKey ek = (java.security.interfaces.EdECPrivateKey) k;
                byte[] seed = ek.getBytes().orElseThrow(() -> new IllegalStateException("no seed"));
                KeyPairGenerator g = KeyPairGenerator.getInstance("Ed25519");
                g.initialize(new java.security.spec.NamedParameterSpec("Ed25519"), new FixedRandom(seed));
                System.out.println(Base64.getEncoder().encodeToString(g.generateKeyPair().getPublic().getEncoded()));
                break;
            }
            case "sign": {
                if (args.length < 3) { System.err.println("sign KEYFILE FILE"); System.exit(2); }
                File f = new File(args[2]);
                Signature s = Signature.getInstance("Ed25519");
                s.initSign(load(keyFile));
                s.update(Files.readAllBytes(f.toPath()));
                File out = new File(f.getPath() + ".sig");
                Files.write(out.toPath(), (Base64.getEncoder().encodeToString(s.sign()) + "\n").getBytes(StandardCharsets.US_ASCII));
                System.out.println("signed " + f.getName() + " -> " + out.getName());
                break;
            }
            default: System.err.println("keygen|public|sign"); System.exit(2);
        }
    }

    static PrivateKey load(File f) throws Exception {
        byte[] der = Base64.getDecoder().decode(new String(Files.readAllBytes(f.toPath()), StandardCharsets.US_ASCII).trim());
        return KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(der));
    }

    /** Hands out the given seed, so the key pair generator rebuilds the same pair. */
    static final class FixedRandom extends java.security.SecureRandom {
        private final byte[] seed;
        FixedRandom(byte[] seed) { this.seed = seed.clone(); }
        @Override public void nextBytes(byte[] b) { System.arraycopy(seed, 0, b, 0, Math.min(seed.length, b.length)); }
    }
}
