package com.ping.backend.dto;

import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.SliceImpl;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SliceResponseTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void from_mapsItemsInOrderAndPreservesSliceMetadata() {
        SliceImpl<Integer> slice = new SliceImpl<>(
                List.of(3, 1, 2),
                PageRequest.of(2, 5),
                true
        );

        SliceResponse<String> result = SliceResponse.from(
                slice,
                Object::toString
        );

        assertThat(result.items()).containsExactly("3", "1", "2");
        assertThat(result.page()).isEqualTo(2);
        assertThat(result.size()).isEqualTo(5);
        assertThat(result.hasNext()).isTrue();
    }

    @Test
    void from_emptySlicePreservesRequestedSizeAndSerializesEmptyArray()
            throws Exception {
        SliceResponse<String> result = SliceResponse.from(
                new SliceImpl<>(List.of(), PageRequest.of(0, 20), false),
                Object::toString
        );

        JsonNode json = objectMapper.valueToTree(result);

        assertThat(json.propertyNames()).containsExactlyInAnyOrder(
                "items",
                "page",
                "size",
                "hasNext"
        );
        assertThat(json.get("items").isArray()).isTrue();
        assertThat(json.get("items").isEmpty()).isTrue();
        assertThat(json.get("size").asInt()).isEqualTo(20);
        assertThat(json.has("totalElements")).isFalse();
        assertThat(json.has("totalPages")).isFalse();
        assertThat(json.has("pageable")).isFalse();
        assertThat(json.has("sort")).isFalse();
    }
}
