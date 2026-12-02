package io.github.forsigh.waze.extension.audioapps;

import java.util.Locale;

/**
 * The few visible strings, French and English. Literals rather than resources: an extension ships no
 * resource table, and anything but French reads English.
 */
final class Texts {

    private static boolean french() {
        return "fr".equals(Locale.getDefault().getLanguage());
    }

    private Texts() {
    }

    /** Label under the tile in Waze's audio panel. */
    static String addTile() {
        return french() ? "Ajouter" : "Add app";
    }

    static String title() {
        return french() ? "Applications audio" : "Audio apps";
    }

    static String subtitle() {
        return french()
                ? "Choisissez les applications que Waze propose dans son lecteur audio."
                : "Choose the apps Waze offers in its audio player.";
    }

    static String empty() {
        return french() ? "Aucune application multimédia trouvée sur ce téléphone."
                : "No media app found on this phone.";
    }

    static String done() {
        return french() ? "Terminé" : "Done";
    }

    static String restartNote() {
        return french() ? "Waze redémarre pour appliquer les changements."
                : "Waze restarts to apply changes.";
    }
}
