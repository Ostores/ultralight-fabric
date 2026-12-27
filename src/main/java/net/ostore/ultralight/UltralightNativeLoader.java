package net.ostore.ultralight;

import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Chargement des natifs Ultralight 1.4 (SDK + pont JNI Luminescence) — <b>téléchargés au
 * premier lancement</b> (façon MCEF), pas embarqués dans le jar.
 *
 * <p>Au 1er run : détection de la plateforme → téléchargement de
 * {@code ultralight-natives-<platform>.zip} (bin/ {UL libs + LuminescenceJNI} + resources/)
 * depuis la release GitHub → contrôle de son empreinte → mise en place dans
 * {@code <gameDir>/ultralight-1.4/} → chargement. Ensuite, chaque fichier installé est recontrôlé
 * à chaque lancement (voir {@link UltralightNativePack}).
 *
 * <p>Avantages : jar léger, multi-plateforme, et pas de redistribution des binaires Ultralight
 * (le joueur les récupère et accepte la licence).
 */
final class UltralightNativeLoader {

    private static final Logger LOG = LoggerFactory.getLogger("ultralight/loader");

    static final String SDK_DIR_NAME = "ultralight-1.4";

    /** Base de téléchargement des packs de natifs (release GitHub). Surchargeable via -D : le
     *  miroir doit alors servir les mêmes fichiers, l'empreinte reste contrôlée. */
    private static final String RELEASE_BASE = System.getProperty(
            "ultralight.natives.url",
            "https://github.com/Ostores/ultralight-fabric/releases/download/natives-1.4.0/");

    /** Réservé au développement : charge sans contrôle les natifs posés à la main dans bin/. */
    private static final boolean UNVERIFIED = Boolean.getBoolean("ultralight.natives.unverified");

    private static volatile boolean loaded = false;
    private static Path loadedSdkDir = null;

    private UltralightNativeLoader() {}

    static Path getSdkDir() { return loadedSdkDir; }
    static boolean isLoaded() { return loaded; }

    /**
     * Garantit la présence des natifs (téléchargement si besoin) puis les charge.
     * @return racine du SDK (contenant {@code resources/}) ou {@code null} en cas d'échec.
     */
    static Path load() {
        if (loaded) return loadedSdkDir;

        String platform = detectPlatform();
        if (platform == null) {
            LOG.error("[ul] Plateforme non supportée : {}", System.getProperty("os.name"));
            return null;
        }

        Path sdkDir = FabricLoader.getInstance().getGameDir().resolve(SDK_DIR_NAME);
        Path binDir = sdkDir.resolve("bin");
        UltralightNativePack pack = UltralightNativePack.forPlatform(platform);
        boolean unverified = UNVERIFIED && nativesComplete(platform, binDir);
        if (unverified) {
            LOG.warn("[ul] -Dultralight.natives.unverified : natifs de {} chargés SANS contrôle "
                    + "d'empreinte. Réservé au développement.", binDir);
        } else if (pack == null) {
            LOG.error("[ul] Aucune empreinte connue pour {} : natifs refusés.", platform);
            return null;
        } else if (!pack.ensureInstalled(sdkDir, UltralightNativeLoader::download)) {
            return null;
        }

        try {
            // Indique à Luminescence où trouver SON pont JNI (qu'on a téléchargé dans bin/).
            Path jni = binDir.resolve(jniLibName(platform));
            if (Files.isRegularFile(jni)) {
                System.setProperty("ultralight.native.path", jni.toAbsolutePath().toString());
            }
            // Précharge les deps système bundlées (ex. libbz2 absente d'un runtime minimal/Flatpak)
            // AVANT que Luminescence ne charge libWebCore → le linker les résout depuis la mémoire.
            preloadBundledDeps(platform, unverified ? listFiles(binDir) : pack.libraries(binDir));
            me.ayydxn.luminescence.internal.UltralightNativeLoader.load(binDir.toAbsolutePath());
        } catch (Throwable t) {
            LOG.error("[ul] Chargement des natifs Ultralight 1.4 / Luminescence échoué", t);
            return null;
        }

        loadedSdkDir = sdkDir;
        loaded = true;
        LOG.info("[ul] Natifs Ultralight 1.4 (WebKit 615) chargés [{}].", platform);
        return sdkDir;
    }

    private static void download(String fileName, Path dest) throws Exception {
        String url = RELEASE_BASE + fileName;
        LOG.info("[ul] Téléchargement des natifs Ultralight 1.4 depuis {} …", url);
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).GET().build();
        HttpResponse<Path> resp = client.send(req, HttpResponse.BodyHandlers.ofFile(dest));
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + resp.statusCode() + " pour " + url);
        }
    }

    /**
     * Précharge les bibliothèques d'appoint du pack (toute lib partagée de la liste qui
     * n'est pas un binaire principal du SDK) AVANT que Luminescence ne charge le SDK. Utile quand
     * une dépendance système de {@code libWebCore} manque (ex. {@code libbz2.so.1.0} dans un
     * runtime minimal / sandbox Flatpak) : une fois la lib chargée en mémoire, le linker la résout
     * pour satisfaire les entrées NEEDED. Plusieurs passes → gère les inter-dépendances.
     * Windows : rien (les DLLs embarquent/chargent leurs deps autrement).
     */
    private static void preloadBundledDeps(String platform, List<Path> libraries) {
        if (platform.startsWith("windows")) return;
        String ext = platform.startsWith("macos") ? ".dylib" : ".so";
        List<String> mainLibs = List.of(
                "libWebCore", "libUltralight", "libUltralightCore", "libAppCore", "libLuminescenceJNI");
        List<Path> helpers = new ArrayList<>();
        for (Path p : libraries) {
            String n = p.getFileName().toString();
            int idx = n.indexOf(ext);
            if (idx < 0) continue;                                  // pas une lib partagée
            if (!mainLibs.contains(n.substring(0, idx))) helpers.add(p); // "libbz2" pour libbz2.so.1.0
        }
        if (helpers.isEmpty()) return;
        List<Path> pending = new ArrayList<>(helpers);
        boolean progress = true;
        while (progress && !pending.isEmpty()) {
            progress = false;
            List<Path> still = new ArrayList<>();
            for (Path p : pending) {
                try { System.load(p.toAbsolutePath().toString()); progress = true; }
                catch (Throwable t) { still.add(p); }       // deps pas encore satisfaites → passe suivante
            }
            pending = still;
        }
        int ok = helpers.size() - pending.size();
        if (ok > 0)  LOG.info("[ul] {} lib(s) d'appoint préchargée(s) depuis bin/.", ok);
        if (!pending.isEmpty()) LOG.warn("[ul] Libs d'appoint non préchargées : {}", pending);
    }

    /** Contenu de bin/, pour le seul mode sans contrôle. */
    private static List<Path> listFiles(Path dir) {
        try (var s = Files.list(dir)) {
            return s.filter(Files::isRegularFile).toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String jniLibName(String platform) {
        if (platform.startsWith("windows")) return "LuminescenceJNI.dll";
        if (platform.startsWith("macos"))   return "libLuminescenceJNI.dylib";
        return "libLuminescenceJNI.so";
    }

    /** Bibliothèque cœur du SDK Ultralight (WebCore) — sa présence = SDK réellement installé. */
    private static String sdkCoreLibName(String platform) {
        if (platform.startsWith("windows")) return "WebCore.dll";
        if (platform.startsWith("macos"))   return "libWebCore.dylib";
        return "libWebCore.so";
    }

    /** Vrai si le pont JNI <b>et</b> le cœur du SDK Ultralight sont présents dans {@code bin/}. */
    private static boolean nativesComplete(String platform, Path binDir) {
        return Files.isRegularFile(binDir.resolve(jniLibName(platform)))
            && Files.isRegularFile(binDir.resolve(sdkCoreLibName(platform)));
    }

    /** Doit correspondre aux noms de packs et au loader Luminescence. */
    private static String detectPlatform() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        boolean arm = arch.contains("aarch64") || arch.contains("arm");
        if (os.contains("win"))  return "windows-x64";
        if (os.contains("mac"))  return arm ? "macos-arm64" : "macos-x64";
        if (os.contains("nux") || os.contains("nix")) return arm ? "linux-arm64" : "linux-x64";
        return null;
    }
}
