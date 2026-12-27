package net.ostore.ultralight;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UltralightNativePackTest {

    private static final Map<String, String> CONTENT = new LinkedHashMap<>();
    static {
        CONTENT.put("bin/libWebCore.so", "coeur");
        CONTENT.put("bin/libbz2.so.1.0", "appoint");
        CONTENT.put("resources/cacert.pem", "certificats");
    }

    @TempDir Path tmp;
    private Path sdk;
    private Path goodZip;
    private UltralightNativePack pack;
    private final AtomicInteger downloads = new AtomicInteger();

    @BeforeEach
    void setUp() throws IOException {
        sdk = tmp.resolve("ultralight-1.4");
        goodZip = zip("bon.zip", CONTENT);
        StringBuilder manifest = new StringBuilder(
                UltralightNativePack.sha256(goodZip) + "  ultralight-natives-test-x64.zip\n");
        for (var e : CONTENT.entrySet()) {
            Path f = Files.writeString(tmp.resolve("ref"), e.getValue());
            manifest.append(UltralightNativePack.sha256(f)).append("  ").append(e.getKey()).append("\r\n");
        }
        pack = UltralightNativePack.parse("test-x64", manifest.toString());
    }

    private Path zip(String name, Map<String, String> entries) throws IOException {
        Path zip = tmp.resolve(name);
        try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (var e : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(e.getKey()));
                out.write(e.getValue().getBytes());
                out.closeEntry();
            }
        }
        return zip;
    }

    private boolean install(Path served) {
        return pack.ensureInstalled(sdk, (name, dest) -> {
            downloads.incrementAndGet();
            Files.copy(served, dest, StandardCopyOption.REPLACE_EXISTING);
        });
    }

    private boolean offline() {
        return pack.ensureInstalled(sdk, (name, dest) -> {
            downloads.incrementAndGet();
            throw new IOException("hors ligne");
        });
    }

    private List<String> sdkContent() throws IOException {
        if (!Files.exists(sdk)) return List.of();
        try (var walk = Files.walk(sdk)) {
            return walk.filter(Files::isRegularFile)
                    .map(p -> sdk.relativize(p).toString().replace('\\', '/'))
                    .sorted().collect(Collectors.toList());
        }
    }

    @Test
    void bonZipAccepteEtPasRetelecharge() throws IOException {
        assertTrue(install(goodZip));
        assertEquals(CONTENT.keySet().stream().sorted().toList(), sdkContent());
        assertTrue(offline(), "des fichiers conformes ne demandent aucun réseau");
        assertEquals(1, downloads.get());
    }

    @Test
    void zipModifieRefuseEtRienExtrait() throws IOException {
        Map<String, String> evil = new LinkedHashMap<>(CONTENT);
        evil.put("bin/libWebCore.so", "piege");
        assertFalse(install(zip("piege.zip", evil)));
        assertEquals(List.of(), sdkContent());
        try (var left = Files.list(sdk)) {
            assertEquals(0, left.count(), "ni zip ni dossier temporaire ne restent");
        }
    }

    @Test
    void zipModifieNeTouchePasAUneInstallationExistante() throws IOException {
        assertTrue(install(goodZip));
        Files.writeString(sdk.resolve("bin/libWebCore.so"), "altere");
        Map<String, String> evil = new LinkedHashMap<>(CONTENT);
        evil.put("bin/libevil.so", "piege");
        assertFalse(install(zip("piege.zip", evil)));
        assertEquals("altere", Files.readString(sdk.resolve("bin/libWebCore.so")));
        assertFalse(Files.exists(sdk.resolve("bin/libevil.so")));
    }

    @Test
    void fichierModifieDetecteEtReinstalle() throws IOException {
        assertTrue(install(goodZip));
        for (String name : List.of("bin/libWebCore.so", "resources/cacert.pem")) {
            Files.writeString(sdk.resolve(name), "altere");
            assertEquals(List.of("modifié : " + name), pack.verify(sdk));
            assertFalse(offline(), "un fichier altéré n'est jamais chargé");
            assertTrue(install(goodZip));
            assertEquals(CONTENT.get(name), Files.readString(sdk.resolve(name)));
        }
    }

    @Test
    void bibliothequeAjouteeNonChargee() throws IOException {
        assertTrue(install(goodZip));
        Path added = Files.writeString(sdk.resolve("bin/libevil.so"), "piege");
        assertEquals(List.of("en trop : bin/libevil.so"), pack.verify(sdk));
        assertFalse(pack.libraries(sdk.resolve("bin")).contains(added));
        assertFalse(offline());
        assertTrue(install(goodZip));
        assertFalse(Files.exists(added));
    }

    @Test
    void sousDossierAjouteDansBinDetecte() throws IOException {
        assertTrue(install(goodZip));
        Files.createDirectories(sdk.resolve("bin/glibc-hwcaps"));
        Files.writeString(sdk.resolve("bin/glibc-hwcaps/libbz2.so.1.0"), "piege");
        assertEquals(List.of("en trop : bin/glibc-hwcaps/libbz2.so.1.0"), pack.verify(sdk));
    }

    @Test
    void fichierDuFinderTolere() throws IOException {
        assertTrue(install(goodZip));
        Files.writeString(sdk.resolve("bin/.DS_Store"), "x");
        assertTrue(offline());
    }

    @Test
    void installationInterrompueNettoyee() throws IOException {
        Path left = Files.createDirectories(sdk.resolve(".installation-123/contenu/bin"));
        Files.writeString(left.resolve("libWebCore.so"), "moitie");
        assertTrue(install(goodZip));
        assertEquals(CONTENT.keySet().stream().sorted().toList(), sdkContent());
    }

    @Test
    void zipConformeMaisListeDifferenteRefuse() throws IOException {
        Path other = Files.writeString(tmp.resolve("ref"), "autre");
        var wrong = UltralightNativePack.parse("test-x64",
                UltralightNativePack.sha256(goodZip) + "  ultralight-natives-test-x64.zip\n"
                        + UltralightNativePack.sha256(other) + "  bin/libWebCore.so\n");
        assertFalse(wrong.ensureInstalled(sdk,
                (name, dest) -> Files.copy(goodZip, dest, StandardCopyOption.REPLACE_EXISTING)));
        assertEquals(List.of(), sdkContent());
    }

    @Test
    void plateformeInconnueRefusee() {
        assertNull(UltralightNativePack.forPlatform("linux-arm64"));
        assertNull(UltralightNativePack.forPlatform("macos-x64"));
    }

    @Test
    void listesEmbarquees() {
        for (String platform : List.of("linux-x64", "macos-arm64", "windows-x64")) {
            UltralightNativePack embedded = UltralightNativePack.forPlatform(platform);
            assertNotNull(embedded, platform);
            assertEquals("ultralight-natives-" + platform + ".zip", embedded.zipName());
            assertTrue(embedded.libraries(Path.of("bin")).stream()
                    .anyMatch(p -> p.getFileName().toString().contains("LuminescenceJNI")), platform);
        }
    }
}
