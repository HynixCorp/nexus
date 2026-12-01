package us.jcedeno.nexus.uhc.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InventoryFilesTest {
    @TempDir Path temporary;

    @Test void replacesANamedExportAndLeavesNoTemporaryFiles() throws Exception {
        var files = new InventoryFiles(temporary.resolve("inventories"));
        files.save(" Finals-Kit ", "AAAA");
        files.save("finals-kit", "BBBB");

        assertThat(files.load("FINALS-KIT")).isEqualTo("BBBB");
        try (var listing = Files.list(temporary.resolve("inventories"))) {
            assertThat(listing.map(path -> path.getFileName().toString())).containsExactly("finals-kit.inv");
        }
    }

    @Test void rejectsTraversalUnknownNamesAndForeignFiles() throws Exception {
        var files = new InventoryFiles(temporary);
        assertThatIllegalArgumentException().isThrownBy(() -> files.load("../server"));
        assertThatIllegalArgumentException().isThrownBy(() -> files.load("missing")).withMessageContaining("Unknown");
        Files.writeString(temporary.resolve("foreign.inv"), "not an export");
        assertThatIllegalArgumentException().isThrownBy(() -> files.load("foreign")).withMessageContaining("Unrecognized");
    }
}
