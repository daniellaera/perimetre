package ch.perimetre.sitg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import ch.perimetre.dossier.Dossier;
import ch.perimetre.dossier.Groupe;

/**
 * SitgImporter.toDossiers refuses a batch that looks like a changed source (fields gone, statut vocabulary
 * renamed) instead of importing nothing or every dossier as IGNORE; a few odd features are only skipped.
 */
class SitgSourceGuardTest {

    private static final long DAY = 1796774400000L; // 2026-12-09

    @Test
    void aNormalBatchIsMapped() {
        List<Dossier> rows = SitgImporter.toDossiers(List.of(feature("DD 1/1", "INSTRUCTION"), feature("DD 2/1", "RENVOYE")));

        assertThat(rows).extracting(Dossier::groupe).containsExactly(Groupe.DEPOSE, Groupe.IGNORE);
    }

    @Test
    void aFewBrokenFeaturesAreSkipped() {
        List<SitgPage.Feature> features = features(100, "INSTRUCTION");
        for (int i = 0; i < 9; i++) {
            features.add(new SitgPage.Feature(point(), attributes(null, "INSTRUCTION")));
        }

        assertThat(SitgImporter.toDossiers(features)).hasSize(100);
    }

    @Test
    void aBatchWhereEveryFeatureLacksItsFieldsIsRefused() {
        // What the uppercase layer would have given a case-sensitive mapper: every property null.
        List<SitgPage.Feature> features = IntStream.range(0, 3)
                .mapToObj(i -> new SitgPage.Feature(point(),
                        new SitgPage.Attributes(null, null, null, null, null, null, null, null, null)))
                .toList();

        assertThatThrownBy(() -> SitgImporter.toDossiers(features))
                .isInstanceOf(SitgSourceException.class)
                .hasMessageContaining("3 of 3 features lack id_dossier");
    }

    @Test
    void manyBrokenFeaturesAreRefused() {
        List<SitgPage.Feature> features = features(80, "INSTRUCTION");
        features.addAll(IntStream.range(0, 20).mapToObj(i -> new SitgPage.Feature(null, attributes("X " + i, "ACCEPTE")))
                .toList());

        assertThatThrownBy(() -> SitgImporter.toDossiers(features)).isInstanceOf(SitgSourceException.class)
                .hasMessageContaining("20 of 100 features");
    }

    @Test
    void aFewUnknownStatutsAreImportedAsIgnore() {
        List<SitgPage.Feature> features = features(100, "ACCEPTE");
        features.add(feature("DD 999/1", "NOUVEAU STATUT"));

        List<Dossier> rows = SitgImporter.toDossiers(features);

        assertThat(rows).filteredOn(d -> d.idDossier().equals("DD 999/1")).singleElement()
                .extracting(Dossier::groupe).isEqualTo(Groupe.IGNORE);
    }

    @Test
    void aRenamedStatutVocabularyIsRefused() {
        List<SitgPage.Feature> features = features(50, "ACCEPTE");
        features.addAll(features(50, "Instruction en cours"));

        assertThatThrownBy(() -> SitgImporter.toDossiers(features))
                .isInstanceOf(SitgSourceException.class)
                .hasMessageContaining("50 of 100 dossiers have a statut the mapping does not know")
                .hasMessageContaining("Instruction en cours");
    }

    @Test
    void nullStatutsAreNotAVocabularyChange() {
        List<SitgPage.Feature> features = features(50, null);

        assertThat(SitgImporter.toDossiers(features)).extracting(Dossier::groupe).containsOnly(Groupe.IGNORE);
    }

    private static List<SitgPage.Feature> features(int n, String statut) {
        List<SitgPage.Feature> list = new ArrayList<>();
        String prefix = "DD " + (statut == null ? "null" : statut.hashCode()) + "/";
        for (int i = 0; i < n; i++) {
            list.add(feature(prefix + i, statut));
        }
        return list;
    }

    private static SitgPage.Feature feature(String id, String statut) {
        return new SitgPage.Feature(point(), attributes(id, statut));
    }

    private static SitgPage.Attributes attributes(String id, String statut) {
        return new SitgPage.Attributes(id, "DD", "--", "Non renseigné", "Villa", statut, DAY, DAY, null);
    }

    private static SitgPage.Geometry point() {
        return new SitgPage.Geometry("Point", List.of(6.15, 46.2));
    }
}
