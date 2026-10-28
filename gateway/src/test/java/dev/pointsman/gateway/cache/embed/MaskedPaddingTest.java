package dev.pointsman.gateway.cache.embed;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class MaskedPaddingTest {
    @Test
    void trimsOnlyTheCommonMaskedSuffixAndPreservesPositionsAndTypes() {
        long[][] ids = {{101, 20, 102, 0, 0}, {0, 101, 30, 102, 0}};
        long[][] masks = {{1, 1, 1, 0, 0}, {0, 1, 1, 1, 0}};
        long[][] types = {{0, 0, 0, 0, 0}, {0, 0, 1, 1, 0}};
        var result = SessionConfiguredEmbeddingModel.trimMaskedPadding(ids, masks, types);
        assertThat(result.inputIds()).isDeepEqualTo(new long[][] {{101, 20, 102, 0}, {0, 101, 30, 102}});
        assertThat(result.attentionMask()).isDeepEqualTo(new long[][] {{1, 1, 1, 0}, {0, 1, 1, 1}});
        assertThat(result.tokenTypeIds()).isDeepEqualTo(new long[][] {{0, 0, 0, 0}, {0, 0, 1, 1}});
        assertThat(ids[0]).hasSize(5);
    }

    @Test
    void keepsInteriorMasksAndEveryActiveTokenThroughTheFullWindow() {
        long[][] ids = {new long[512]};
        long[][] masks = {new long[512]};
        long[][] types = {new long[512]};
        ids[0][511] = 102; masks[0][0] = 1; masks[0][511] = 1;
        var result = SessionConfiguredEmbeddingModel.trimMaskedPadding(ids, masks, types);
        assertThat(result.inputIds()).isSameAs(ids);
        assertThat(result.attentionMask()[0][256]).isZero();
    }

    @Test
    void allMaskedInputNeverBecomesAnEmptyOnnxTensor() {
        long[][] input = {{0, 0}};
        assertThat(SessionConfiguredEmbeddingModel.trimMaskedPadding(input, input, input).inputIds()).isSameAs(input);
    }
}
