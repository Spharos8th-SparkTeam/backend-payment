package com.spark.backend_payment.common.response;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ApiResponseTest {

    private final JsonMapper jsonMapper = JsonMapper.builder().findAndAddModules().build();

    @Test
    @DisplayName("success(data)는 success=true와 data, timestamp를 포함한다")
    void successWithData() {
        ApiResponse<Map<String, String>> response = ApiResponse.success(Map.of("result", "ok"));

        assertThat(response.isSuccess()).isTrue();
        assertThat(response.getTimestamp()).isNotNull();
        assertThat(response.getData()).containsEntry("result", "ok");

        JsonNode json = jsonMapper.readTree(jsonMapper.writeValueAsString(response));
        assertThat(json.get("success").booleanValue()).isTrue();
        assertThat(json.get("timestamp").asString()).isNotBlank();
        assertThat(json.get("data").get("result").asString()).isEqualTo("ok");
    }

    @Test
    @DisplayName("success()는 success=true와 null data를 반환한다")
    void successWithoutData() {
        ApiResponse<Void> response = ApiResponse.success();

        assertThat(response.isSuccess()).isTrue();
        assertThat(response.getTimestamp()).isNotNull();
        assertThat(response.getData()).isNull();

        JsonNode json = jsonMapper.readTree(jsonMapper.writeValueAsString(response));
        assertThat(json.get("success").booleanValue()).isTrue();
        assertThat(json.get("timestamp").asString()).isNotBlank();
        assertThat(json.get("data").isNull()).isTrue();
    }
}
