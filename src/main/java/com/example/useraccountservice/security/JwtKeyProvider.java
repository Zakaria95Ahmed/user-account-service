package com.example.useraccountservice.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
@Slf4j
public class JwtKeyProvider {

    private static final int MIN_RSA_KEY_BITS = 2048;

    private final RSAPrivateKey privateKey;
    private final RSAPublicKey publicKey;
    private final String kid;
    private final Map<String, Object> jwksDocument;

    public JwtKeyProvider(
            @Value("${jwt.private-key-b64:}") String privateKeyB64,
            @Value("${jwt.public-key-b64:}") String publicKeyB64,
            @Value("${jwt.generate-ephemeral-keys:false}") boolean generateEphemeralKeys
    ) {
        boolean hasPrivate = privateKeyB64 != null && !privateKeyB64.isBlank();
        boolean hasPublic = publicKeyB64 != null && !publicKeyB64.isBlank();

        if (hasPrivate && hasPublic) {
            this.privateKey = parsePrivateKey(privateKeyB64);
            this.publicKey = parsePublicKey(publicKeyB64);
            validateKeyPair(this.privateKey, this.publicKey);
        } else if (!hasPrivate && !hasPublic && generateEphemeralKeys) {
            KeyPair keyPair = generateEphemeralRsaKeyPair();
            this.privateKey = (RSAPrivateKey) keyPair.getPrivate();
            this.publicKey = (RSAPublicKey) keyPair.getPublic();
            log.warn("Generated ephemeral in-memory RS256 keypair (test mode only)");
        } else {
            throw new IllegalStateException(
                    "JWT_PRIVATE_KEY_B64 (PKCS#8 DER base64) and JWT_PUBLIC_KEY_B64 (X.509 DER base64) must both be configured"
            );
        }

        String n = base64UrlUnsigned(this.publicKey.getModulus());
        String e = base64UrlUnsigned(this.publicKey.getPublicExponent());
        // RFC 7638 canonical JWK thumbprint (SHA-256, base64url without padding)
        String canonicalJwk = "{\"e\":\"" + e + "\",\"kty\":\"RSA\",\"n\":\"" + n + "\"}";
        this.kid = HashUtils.sha256Base64Url(canonicalJwk.getBytes(StandardCharsets.UTF_8));

        Map<String, Object> jwk = new LinkedHashMap<>();
        jwk.put("kty", "RSA");
        jwk.put("use", "sig");
        jwk.put("alg", "RS256");
        jwk.put("kid", this.kid);
        jwk.put("n", n);
        jwk.put("e", e);

        this.jwksDocument = Map.of("keys", List.of(Map.copyOf(jwk)));
        log.info("Initialized RS256 signing/verification keys (kid={})", this.kid);
    }

    public RSAPrivateKey getPrivateKey() {
        return privateKey;
    }

    public RSAPublicKey getPublicKey() {
        return publicKey;
    }

    public String getKid() {
        return kid;
    }

    public Map<String, Object> getJwksDocument() {
        return jwksDocument;
    }

    private RSAPrivateKey parsePrivateKey(String base64) {
        try {
            byte[] der = Base64.getDecoder().decode(base64.replaceAll("\\s+", ""));
            KeyFactory keyFactory = KeyFactory.getInstance("RSA");
            return (RSAPrivateKey) keyFactory.generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (Exception ex) {
            throw new IllegalStateException("Invalid JWT_PRIVATE_KEY_B64 (expected PKCS#8 DER base64 RSA key)", ex);
        }
    }

    private RSAPublicKey parsePublicKey(String base64) {
        try {
            byte[] der = Base64.getDecoder().decode(base64.replaceAll("\\s+", ""));
            KeyFactory keyFactory = KeyFactory.getInstance("RSA");
            return (RSAPublicKey) keyFactory.generatePublic(new X509EncodedKeySpec(der));
        } catch (Exception ex) {
            throw new IllegalStateException("Invalid JWT_PUBLIC_KEY_B64 (expected X.509 DER base64 RSA key)", ex);
        }
    }

    private void validateKeyPair(RSAPrivateKey priv, RSAPublicKey pub) {
        if (pub.getModulus().bitLength() < MIN_RSA_KEY_BITS) {
            throw new IllegalStateException("RSA public key must be at least " + MIN_RSA_KEY_BITS + " bits");
        }
        if (priv instanceof RSAPrivateCrtKey crtKey) {
            if (!crtKey.getModulus().equals(pub.getModulus())
                    || !crtKey.getPublicExponent().equals(pub.getPublicExponent())) {
                throw new IllegalStateException("JWT_PRIVATE_KEY_B64 does not match JWT_PUBLIC_KEY_B64");
            }
            return;
        }
        try {
            byte[] probe = "novabank-keypair-check".getBytes(StandardCharsets.UTF_8);
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(priv);
            signer.update(probe);
            byte[] sig = signer.sign();

            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(pub);
            verifier.update(probe);
            if (!verifier.verify(sig)) {
                throw new IllegalStateException("JWT_PRIVATE_KEY_B64 does not match JWT_PUBLIC_KEY_B64");
            }
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to verify RSA keypair consistency", ex);
        }
    }

    private KeyPair generateEphemeralRsaKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(MIN_RSA_KEY_BITS);
            return generator.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to generate ephemeral RSA keypair", ex);
        }
    }

    private String base64UrlUnsigned(BigInteger value) {
        byte[] signedBytes = value.toByteArray();
        int offset = 0;
        while (offset < signedBytes.length - 1 && signedBytes[offset] == 0) {
            offset++;
        }
        byte[] unsigned = new byte[signedBytes.length - offset];
        System.arraycopy(signedBytes, offset, unsigned, 0, unsigned.length);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(unsigned);
    }
}