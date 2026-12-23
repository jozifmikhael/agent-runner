package dev.agentrunner.controlplane.template.controller;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import dev.agentrunner.controlplane.template.service.TemplateService;

@WebMvcTest(TemplateController.class)
class TemplateControllerTest {

    private static final String VALIDATION_FAILED = "urn:agent-runner:problem:validation-failed";

    @Autowired
    private MockMvcTester mvc;

    @MockitoBean
    private TemplateService templateService;

    @Test
    void blankNameReturnsBadRequest() {
        assertInvalidField("{\"name\":\" \",\"task\":\"t\"}", "name");
    }

    @Test
    void nameOver64ReturnsBadRequest() {
        assertInvalidField("{\"name\":\"%s\",\"task\":\"t\"}".formatted("n".repeat(65)), "name");
    }

    @Test
    void nulInNameReturnsBadRequest() {
        assertInvalidField("{\"name\":\"a\\u0000b\",\"task\":\"t\"}", "name");
    }

    @Test
    void blankTaskReturnsBadRequest() {
        assertInvalidField("{\"name\":\"n\",\"task\":\" \"}", "task");
    }

    @Test
    void taskOver3000ReturnsBadRequest() {
        assertInvalidField("{\"name\":\"n\",\"task\":\"%s\"}".formatted("t".repeat(3001)), "task");
    }

    @Test
    void nulInTaskReturnsBadRequest() {
        assertInvalidField("{\"name\":\"n\",\"task\":\"a\\u0000b\"}", "task");
    }

    @Test
    void uppercaseTagReturnsBadRequest() {
        assertInvalidField("{\"name\":\"n\",\"task\":\"t\",\"tags\":[\"Bug\"]}", "tags[0]");
    }

    @Test
    void elevenTagsReturnBadRequest() {
        assertInvalidField("{\"name\":\"n\",\"task\":\"t\",\"tags\":[\"a\",\"b\",\"c\",\"d\",\"e\","
                + "\"f\",\"g\",\"h\",\"i\",\"j\",\"k\"]}", "tags");
    }

    @Test
    void duplicateTagsReturnBadRequest() {
        assertInvalidField("{\"name\":\"n\",\"task\":\"t\",\"tags\":[\"a\",\"a\"]}", "tags");
    }

    @Test
    void nullTagReturnsBadRequest() {
        assertInvalidField("{\"name\":\"n\",\"task\":\"t\",\"tags\":[\"a\",null]}", "tags[1]");
    }

    @Test
    void numericPriorityReturnsBadRequest() {
        assertUnreadable("{\"name\":\"n\",\"task\":\"t\",\"priority\":2}");
    }

    @Test
    void quotedIndexPriorityReturnsBadRequest() {
        assertUnreadable("{\"name\":\"n\",\"task\":\"t\",\"priority\":\"2\"}");
    }

    @Test
    void malformedTemplateIdReturnsBadRequest() {
        assertThat(mvc.delete().uri("/api/v1/runs/templates/not-a-uuid"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo(VALIDATION_FAILED);
    }

    private void assertInvalidField(final String body, final String field) {
        assertThat(post(body))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .hasContentType(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .extractingPath("$.errors[0].field")
                .isEqualTo(field);
    }

    private void assertUnreadable(final String body) {
        assertThat(post(body))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .extractingPath("$.type")
                .isEqualTo(VALIDATION_FAILED);
    }

    private MvcTestResult post(final String body) {
        return mvc.post()
                .uri("/api/v1/runs/templates")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .exchange();
    }
}
