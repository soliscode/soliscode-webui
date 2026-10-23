package com.soliscode.webui.monolith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.metadata.ViewTypeCatalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code webui.packs.dir}: what fails the boot, and what is only reported to the client (#275, ADR-0045 D1). */
class OperatorPacksTest {

    @TempDir
    Path dir;

    @Test
    void blankMeansNoOperatorPacks() {
        assertTrue(OperatorPacks.read("").packs().isEmpty());
        assertTrue(OperatorPacks.read(null).packs().isEmpty());
    }

    @Test
    void aMissingDirectoryFailsTheBoot() {
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> OperatorPacks.read(dir.resolve("nope").toString()));
        assertTrue(e.getMessage().contains("not a directory"), e.getMessage());
    }

    @Test
    void anInstalledPackIsInTheCatalogAndNamesItsBundle() throws IOException {
        PackFixture.install(dir, "probe", "1.0.0");
        final OperatorPacks packs = OperatorPacks.read(dir.toString());
        final OperatorPacks.Pack probe = packs.packs().get("probe");
        assertEquals("probe-abc123.js", probe.bundle());
        assertNull(probe.problem());
        final ViewTypeCatalog catalog =
                ViewTypeConfiguration.load(ViewTypeConfiguration.FIRST_PARTY_PATTERN, packs);
        assertNotNull(catalog.packType("probe.list"));
        assertNotNull(catalog.packType("finance.candlestick"), "first-party packs stay installed");
    }

    @Test
    void aBundleProblemIsReportedNotABootFailure() throws IOException {
        final Path noIndex = PackFixture.install(dir, "a", "1.0.0");
        Files.delete(noIndex.resolve("pack-index.json"));
        final Path noFile = PackFixture.install(dir, "b", "1.0.0");
        Files.delete(noFile.resolve("b-abc123.js"));
        final Path skewed = PackFixture.install(dir, "c", "1.0.0");
        Files.writeString(skewed.resolve("pack-index.json"),
                "{ \"bundle\": \"c-abc123.js\", \"version\": \"0.9.0\" }");
        final Path escaping = PackFixture.install(dir, "d", "1.0.0");
        Files.writeString(escaping.resolve("pack-index.json"),
                "{ \"bundle\": \"../a/pack.json\", \"version\": \"1.0.0\" }");

        final Path linked = PackFixture.install(dir, "e", "1.0.0");
        final Path outside = Files.writeString(dir.resolve("outside.js"), "export default {};");
        Files.delete(linked.resolve("e-abc123.js"));
        Files.createSymbolicLink(linked.resolve("e-abc123.js"), outside);

        final OperatorPacks packs = OperatorPacks.read(dir.toString());
        assertTrue(packs.packs().get("a").problem().contains("no readable pack-index.json"));
        // A bundle symlinked out of its pack is refused HERE, as the controller would refuse to serve it.
        assertTrue(packs.packs().get("e").problem().contains("names no bundle file"));
        assertTrue(packs.packs().get("b").problem().contains("names no bundle file"));
        assertTrue(packs.packs().get("c").problem().contains("built from version 0.9.0"));
        assertTrue(packs.packs().get("d").problem().contains("names no bundle file"));
        for (final OperatorPacks.Pack p : packs.packs().values()) {
            assertNull(p.bundle(), p.id());
        }
    }

    @Test
    void aDirectoryNotNamedByItsIdFailsTheBoot() throws IOException {
        final Path pack = Files.createDirectories(dir.resolve("wrong"));
        Files.writeString(pack.resolve("pack.json"), PackFixture.declaration("probe", "1.0.0"));
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> OperatorPacks.read(dir.toString()));
        assertTrue(e.getMessage().contains("must be named by its id"), e.getMessage());
    }

    @Test
    void anInvalidDeclarationFailsTheBootNamingTheFile() throws IOException {
        final Path pack = PackFixture.install(dir, "probe", "1.0.0");
        Files.writeString(pack.resolve("pack.json"),
                "{ \"id\": \"probe\", \"version\": \"1.0.0\", \"contract\": 9 }");
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ViewTypeConfiguration.load(ViewTypeConfiguration.FIRST_PARTY_PATTERN,
                        OperatorPacks.read(dir.toString())));
        assertTrue(e.getMessage().contains("probe/pack.json"), e.getMessage());
    }

    @Test
    void anOperatorPackCannotReplaceAFirstPartyOneAndTheFailureNamesBoth() throws IOException {
        PackFixture.install(dir, "finance", "1.0.0");
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ViewTypeConfiguration.load(ViewTypeConfiguration.FIRST_PARTY_PATTERN,
                        OperatorPacks.read(dir.toString())));
        assertTrue(e.getMessage().contains("two panel packs declare the id 'finance'"), e.getMessage());
        assertTrue(e.getMessage().contains("packs/finance/pack.json") && e.getMessage().contains(dir.toString()),
                e.getMessage());
    }
}
