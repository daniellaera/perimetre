package ch.perimetre.sitg;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import ch.perimetre.job.JobRun.Trigger;

// /admin/** is guarded by the ADMIN_TOKEN bearer filter (ch.perimetre.admin).
@RestController
class ImportController {

    private final ImportJob job;

    ImportController(ImportJob job) {
        this.job = job;
    }

    /**
     * {@code mode=incremental} (default) or {@code full}; 409 if an import is already running. {@code ping=true}
     * reports the run to the healthchecks.io check like a scheduled one (to turn it green after a fix).
     */
    @PostMapping("/admin/import")
    ImportJob.RunResult runImport(@RequestParam(defaultValue = "incremental") String mode,
            @RequestParam(defaultValue = "false") boolean ping) {
        ImportMode parsed;
        try {
            parsed = ImportMode.parse(mode);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        return job.run(parsed, Trigger.MANUAL, ping);
    }
}
