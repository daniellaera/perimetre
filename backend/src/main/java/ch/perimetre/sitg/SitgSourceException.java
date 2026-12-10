package ch.perimetre.sitg;

/**
 * SITG's dossier layer is not what the importer can read: moved or removed, fields renamed or dropped, or
 * values it does not know. The import is refused before anything is written (the run ends FAILED and a
 * scheduled one pings /fail); the message says what changed.
 */
class SitgSourceException extends IllegalStateException {

    SitgSourceException(String message) {
        super(message);
    }
}
