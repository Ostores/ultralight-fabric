package net.ostore.ultralight;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Empreintes SHA-256 d'un pack de natifs, et installation vérifiée de ce pack.
 *
 * <p>Les empreintes voyagent dans le jar du mod : un fichier remplacé sur la release GitHub (ou
 * sur le disque du joueur) ne correspond plus et n'est pas chargé. Sans dépendance à Minecraft ni
 * à Fabric, pour rester testable.
 */
final class UltralightNativePack {

    private static final Logger LOG = LoggerFactory.getLogger("ultralight/loader");

    private static final String MANIFEST_DIR = "/net/ostore/ultralight/natives/";

    /** Récupère le zip du pack. Abstrait pour que les tests se passent du réseau. */
    interface Downloader {
        void download(String fileName, Path dest) throws Exception;
    }

    private final String platform;
    private final String zipSha256;
    /** Chemin relatif au dossier du SDK ({@code bin/...}, {@code resources/...}) → empreinte. */
    private final Map<String, String> files;

    private UltralightNativePack(String platform, String zipSha256, Map<String, String> files) {
        this.platform = platform;
        this.zipSha256 = zipSha256;
        this.files = files;
    }

    String zipName() { return zipName(platform); }

    private static String zipName(String platform) { return "ultralight-natives-" + platform + ".zip"; }

    /** @return le pack inscrit dans le mod, ou {@code null} si la plateforme n'en a pas. */
    static UltralightNativePack forPlatform(String platform) {
        try (InputStream in = UltralightNativePack.class.getResourceAsStream(MANIFEST_DIR + platform + ".sha256")) {
            if (in == null) return null;
            return parse(platform, new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            LOG.error("[ul] Liste d'empreintes illisible pour {}", platform, e);
            return null;
        }
    }

    /** Format de {@code sha256sum} : {@code <empreinte>  <chemin>}, la ligne du zip comprise. */
    static UltralightNativePack parse(String platform, String text) {
        String zipSha256 = null;
        Map<String, String> files = new LinkedHashMap<>();
        for (String line : text.split("\\R")) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] parts = line.strip().split("  ", 2);
            if (parts.length != 2 || !parts[0].matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Ligne d'empreinte invalide : " + line);
            }
            if (parts[1].equals(zipName(platform))) {
                zipSha256 = parts[0];
            } else if (parts[1].matches("(bin|resources)/[^\\\\:]+") && !parts[1].contains("..")) {
                files.put(parts[1], parts[0]);
            } else {
                throw new IllegalArgumentException("Chemin inattendu : " + parts[1]);
            }
        }
        if (zipSha256 == null || files.isEmpty()) {
            throw new IllegalArgumentException("Liste d'empreintes incomplète pour " + platform);
        }
        return new UltralightNativePack(platform, zipSha256, files);
    }

    /**
     * Contrôle les fichiers installés. Un fichier en trop dans {@code bin/} compte comme un écart :
     * le système peut le charger à la place d'une dépendance légitime.
     *
     * @return les écarts, liste vide si l'installation est conforme.
     */
    List<String> verify(Path sdkDir) {
        // En parallèle : le contrôle a lieu à chaque lancement, sur une centaine de Mo sous Linux.
        List<String> problems = new ArrayList<>(files.entrySet().parallelStream()
                .map(e -> {
                    Path file = sdkDir.resolve(e.getKey());
                    if (!Files.isRegularFile(file)) return "absent : " + e.getKey();
                    try {
                        return sha256(file).equals(e.getValue()) ? null : "modifié : " + e.getKey();
                    } catch (IOException ex) {
                        return "illisible : " + e.getKey();
                    }
                })
                .filter(p -> p != null)
                .toList());
        Path bin = sdkDir.resolve("bin");
        if (Files.isDirectory(bin)) {
            try {
                Path real = bin.toRealPath();
                try (var walk = Files.walk(real)) {
                    walk.filter(p -> !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).forEach(p -> {
                        String name = "bin/" + real.relativize(p).toString().replace('\\', '/');
                        // Le Finder de macOS en crée un dès qu'on ouvre le dossier.
                        if (!files.containsKey(name) && !name.endsWith("/.DS_Store")) {
                            problems.add("en trop : " + name);
                        }
                    });
                }
            } catch (Exception e) {
                problems.add("illisible : bin/");
            }
        }
        return problems;
    }

    /**
     * Laisse {@code sdkDir} conforme au pack, en le téléchargeant seulement s'il ne l'est pas déjà.
     *
     * @return {@code true} si les natifs peuvent être chargés.
     */
    boolean ensureInstalled(Path sdkDir, Downloader downloader) {
        long start = System.nanoTime();
        List<String> problems = verify(sdkDir);
        if (problems.isEmpty()) {
            LOG.info("[ul] Natifs [{}] vérifiés en {} ms.", platform, (System.nanoTime() - start) / 1_000_000);
            return true;
        }
        if (Files.exists(sdkDir.resolve("bin"))) {
            LOG.warn("[ul] Natifs installés non conformes ({} écart(s), dont {}). Réinstallation.",
                    problems.size(), problems.subList(0, Math.min(5, problems.size())));
        }
        try {
            Files.createDirectories(sdkDir);
            deleteLeftovers(sdkDir);
            Path staging = Files.createTempDirectory(sdkDir, STAGING_PREFIX);
            try {
                Path zip = staging.resolve("pack.zip");
                downloader.download(zipName(), zip);
                install(zip, sdkDir, staging);
            } finally {
                deleteQuietly(staging);
            }
            LOG.info("[ul] Natifs Ultralight 1.4 [{}] installés.", platform);
            return true;
        } catch (Throwable t) {
            LOG.error("[ul] Installation des natifs refusée ou échouée, rien n'est chargé : {}", t.toString());
            return false;
        }
    }

    private static final String STAGING_PREFIX = ".installation-";

    /**
     * Vérifie le zip AVANT toute extraction, l'extrait à côté, puis met les dossiers en place.
     * Une coupure au milieu laisse au pire une installation que {@link #verify} refusera.
     */
    private void install(Path zip, Path sdkDir, Path staging) throws Exception {
        String actual = sha256(zip);
        if (!actual.equals(zipSha256)) {
            Files.delete(zip);
            throw new SecurityException("empreinte de " + zipName() + " inattendue (attendue "
                    + zipSha256 + ", reçue " + actual + "). Le fichier téléchargé est supprimé.");
        }
        Path content = staging.resolve("contenu");
        unzip(zip, content);
        List<String> problems = verify(content);
        if (!problems.isEmpty()) {
            throw new SecurityException("contenu de " + zipName() + " différent de la liste du mod : " + problems);
        }
        for (String dir : List.of("bin", "resources")) {
            Path target = sdkDir.resolve(dir);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) move(target, staging.resolve("ancien-" + dir));
            move(content.resolve(dir), target);
        }
    }

    /** Sous Windows, un antivirus qui lit des DLL tout juste écrites bloque un instant le renommage. */
    private static void move(Path from, Path to) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (IOException e) {
                if (attempt == 20) throw e;
                Thread.sleep(250);
            }
        }
    }

    /** Dézippe en se protégeant du zip-slip. */
    private static void unzip(Path zip, Path destDir) throws IOException {
        Path root = destDir.toAbsolutePath().normalize();
        Files.createDirectories(root);
        try (InputStream fin = Files.newInputStream(zip);
             ZipInputStream zin = new ZipInputStream(fin)) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                Path out = root.resolve(e.getName()).normalize();
                if (!out.startsWith(root)) throw new SecurityException("Zip slip : " + e.getName());
                if (e.isDirectory()) {
                    Files.createDirectories(out);
                } else {
                    Files.createDirectories(out.getParent());
                    Files.copy(zin, out);
                }
                zin.closeEntry();
            }
        }
    }

    /**
     * Bibliothèques d'appoint à précharger : celles de la liste seulement, jamais ce qu'on trouve
     * dans le dossier.
     */
    List<Path> libraries(Path binDir) {
        return files.keySet().stream()
                .filter(name -> name.startsWith("bin/"))
                .map(name -> binDir.resolve(name.substring("bin/".length())))
                .toList();
    }

    static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0; ) digest.update(buffer, 0, n);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Restes d'une installation interrompue (jeu fermé pendant le téléchargement). */
    private static void deleteLeftovers(Path sdkDir) throws IOException {
        try (var entries = Files.newDirectoryStream(sdkDir, STAGING_PREFIX + "*")) {
            entries.forEach(UltralightNativePack::deleteQuietly);
        }
    }

    /** Ne suit pas les liens symboliques : on ne supprime jamais hors du dossier. */
    private static void deleteQuietly(Path root) {
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    Files.delete(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            LOG.debug("[ul] Dossier temporaire conservé : {} ({})", root, e.toString());
        }
    }
}
