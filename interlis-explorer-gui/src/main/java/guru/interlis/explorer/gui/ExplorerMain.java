package guru.interlis.explorer.gui;

import com.formdev.flatlaf.FlatLightLaf;

import java.io.IOException;
import java.util.jar.Manifest;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;

/** Starts the INTERLIS Object Explorer on the Swing event dispatch thread. */
public final class ExplorerMain {
    private ExplorerMain() {}

    /**
     * Prints the packaged application version for {@code --version}, otherwise opens the main window.
     * @throws IOException if the packaged manifest cannot be read
     */
    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--version")) {
            try (var in = ExplorerMain.class.getResourceAsStream("/META-INF/MANIFEST.MF")) {
                if (in == null) throw new IOException("Missing Explorer manifest");
                var attributes = new Manifest(in).getMainAttributes();
                System.out.printf("INTERLIS Object Explorer %s (%s)%n",
                        attributes.getValue("Implementation-Version"), attributes.getValue("Git-Commit"));
            }
            return;
        }
        SwingUtilities.invokeLater(() -> {
            FlatLightLaf.setup();
            UIManager.put("SplitPaneDivider.style", "plain");
            new ExplorerFrame().setVisible(true);
        });
    }
}
