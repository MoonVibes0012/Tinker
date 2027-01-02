// Rev G.2.1 — cek regresi keystore PKCS12 di provider BouncyCastle (BC),
// meniru provider "BC" bawaan Android 8.1 (API 27) yang tidak punya
// SecretKeyFactory untuk PBES2/PBKDF2 (OID 1.2.840.113549.1.5.12/13).
//
// Pemakaian: java -cp bcprov.jar KeystoreCompatCheck.java <p12> <password> <alias>
import java.io.FileInputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Security;
import org.bouncycastle.jce.provider.BouncyCastleProvider;

public class KeystoreCompatCheck {
    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            throw new IllegalArgumentException("pemakaian: <p12> <password> <alias>");
        }
        Security.addProvider(new BouncyCastleProvider());
        KeyStore ks = KeyStore.getInstance("PKCS12", "BC");
        try (FileInputStream in = new FileInputStream(args[0])) {
            ks.load(in, args[1].toCharArray());
        }
        if (!ks.containsAlias(args[2])) {
            throw new IllegalStateException("alias tidak ada: " + args[2]);
        }
        Object rawKey = ks.getKey(args[2], args[1].toCharArray());
        if (!(rawKey instanceof PrivateKey)) {
            throw new IllegalStateException("private key tidak terbaca: " + rawKey);
        }
        PrivateKey key = (PrivateKey) rawKey;
        if (ks.getCertificate(args[2]) == null) {
            throw new IllegalStateException("sertifikat tidak ada: " + args[2]);
        }
        System.out.println("BC PKCS12 load OK: " + args[2] + " (" + key.getAlgorithm() + ")");
    }
}
