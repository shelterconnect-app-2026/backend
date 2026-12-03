package org.shelterconnect.api;

import java.util.*;
import org.shelterconnect.api.auth.JwtTestConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest @AutoConfigureMockMvc @ActiveProfiles("test") @Import(JwtTestConfiguration.class)
class ApiDocumentationTest {
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired RequestMappingHandlerMapping requestMappingHandlerMapping;

    @Test void everyRuntimeApiHasAnAccurateDocumentedRouteAndNoJwtParameter() throws Exception {
        var root=spec();var documented=new TreeSet<String>();
        root.path("paths").properties().forEach(path -> path.getValue().properties().forEach(method -> {
            var op=method.getValue();documented.add(method.getKey().toUpperCase()+" "+path.getKey());
            assertThat(op.path("summary").asText()).isNotBlank();
            assertThat(op.path("tags").size()).isEqualTo(1);
            assertThat(op.path("operationId").asText()).isNotBlank();
            for(var p:op.path("parameters")) assertThat(p.path("name").asText()).isNotEqualTo("jwt");
            assertThat(op.path("responses").has("500")).isTrue();
            assertThat(op.path("responses").has("413")).isTrue();
            assertThat(op.at("/responses/429/headers/Retry-After").isMissingNode()).isFalse();
        }));
        var actual=new TreeSet<String>();
        requestMappingHandlerMapping.getHandlerMethods().forEach((mapping,handler) -> {
            for(String path:mapping.getPatternValues()) if(path.startsWith("/v1/"))
                for(var method:mapping.getMethodsCondition().getMethods()) actual.add(method+" "+path.replace("{*file}","{file}"));
        });
        assertThat(documented).containsExactlyElementsOf(actual).hasSize(114);
        assertThat(root.path("paths").has("/v1/storage/objects/{objectId}")).isFalse();
        assertThat(root.at("/servers/0/url").asText()).isEqualTo("/");
        assertThat(root.at("/components/securitySchemes/supabaseBearer/scheme").asText()).isEqualTo("bearer");
        assertThat(root.path("paths").path("/v1/dogs/{dogId}/assets").path("get").path("security").size()).isZero();
        var meetingScene=root.path("paths").path("/v1/meeting-scenes/{sceneId}/versions/{version}").path("get");
        assertThat(meetingScene.path("security").size()).isZero();
        assertThat(meetingScene.at("/responses/200/content/application~1json/schema/$ref").asText()).endsWith("MeetingSceneResponse");
        for(var p:meetingScene.path("parameters")) assertThat(p.at("/schema/format").asText()).isNotEqualTo("uuid");
        var latestScene=root.path("paths").path("/v1/meeting-scenes/{sceneId}").path("get");
        assertThat(latestScene.path("security").size()).isZero();
        assertThat(latestScene.at("/responses/200/content/application~1json/schema/$ref").asText()).endsWith("MeetingSceneResponse");
        for(var p:latestScene.path("parameters")) assertThat(p.at("/schema/format").asText()).isNotEqualTo("uuid");
        var mapFile=root.path("paths").path("/v1/map-assets/{version}/{mapId}/{file}").path("get");
        assertThat(mapFile.path("security").size()).isZero();
        assertThat(mapFile.at("/responses/200/content").propertyNames()).contains("image/png","application/json");
        assertThat(mapFile.at("/responses/304/content").isMissingNode()).isTrue();
        for(var p:mapFile.path("parameters")) assertThat(p.at("/schema/format").asText()).isNotEqualTo("uuid");
        assertThat(root.path("paths").path("/v1/shelters/{shelterId}/maps").path("get").at("/responses/200/content/application~1json/schema/$ref").asText()).endsWith("ShelterMapList");
        assertThat(root.path("paths").path("/v1/dogs/{dogId}/photos").path("get").path("security").get(0).has("supabaseBearer")).isTrue();
        checkReferences(root,root);
    }
    @Test void requestsAndMapResponsesHaveUsefulSchemasIncludingMultipartAndDistinctJobs() throws Exception {
        var root=spec();var schemas=root.at("/components/schemas");
        assertThat(schemas.path("AssetJob").path("properties").has("actionPlan")).isTrue();
        assertThat(schemas.at("/StyledLearningRecovery/properties/expectedSheetHashes/maxProperties").asInt()).isEqualTo(4);
        assertThat(schemas.at("/StyledLearningRecovery/required").toString()).contains("requestId","expectedSeedHashes","expectedSheetHashes");
        assertThat(schemas.at("/StyledQualityRecheck/required").toString()).contains("expectedSeedHashes","expectedRulesSha256","note");
        assertThat(schemas.at("/StyledMotionContinuation/required").toString()).contains("expectedSeedHashes","expectedSheetHashes","requestId");
        assertThat(root.path("paths").path("/v1/shelter-admin/dogs/{dogId}/styled-assets/{jobId}/repair-continuation").path("post").path("security").get(0).has("supabaseBearer")).isTrue();
        assertThat(root.path("paths").path("/v1/shelter-admin/dogs/{dogId}/styled-assets/{jobId}/quality-recheck").path("post").path("security").get(0).has("supabaseBearer")).isTrue();
        assertThat(schemas.at("/StyledQualityTimeoutResume/required").toString()).contains("expectedCheckpointSha256","expectedSeedHashes","expectedSheetHashes","requestId");
        assertThat(schemas.at("/StyledQualityTimeoutCheckpoint/properties").propertyNames()).contains("checkpointSha256","retriesUsed","phase").doesNotContain("payload","providerJobId");
        assertThat(schemas.at("/StyledPromptResume/required").toString()).contains("requestId","label","expectedSeedHashes","expectedRulesSha256","expectedPromptInputSha256");
        assertThat(schemas.at("/StyledPhotoAnalysisResume/required").toString()).contains("requestId","expectedPhotoSha256","expectedStartedAt","note");
        assertThat(root.path("paths").path("/v1/shelter-admin/dogs/{dogId}/styled-assets/{jobId}/photo-analysis-resume").path("post").path("security").get(0).has("supabaseBearer")).isTrue();
        assertThat(root.path("paths").path("/v1/shelter-admin/dogs/{dogId}/styled-assets/{jobId}/action-extension").path("post").path("security").get(0).has("supabaseBearer")).isTrue();
        assertThat(root.path("paths").path("/v1/shelter-admin/dogs/{dogId}/styled-assets/{jobId}/prompt-resume").path("post").path("security").get(0).has("supabaseBearer")).isTrue();
        assertThat(root.path("paths").path("/v1/shelter-admin/dogs/{dogId}/styled-assets/{jobId}/visual-warnings").path("post").path("security").get(0).has("supabaseBearer")).isTrue();
        assertThat(root.path("paths").path("/v1/shelter-admin/dogs/{dogId}/styled-assets/{jobId}/warnings").path("get").path("security").get(0).has("supabaseBearer")).isTrue();
        assertThat(schemas.path("BehaviorSuggestionJob").path("properties").has("result")).isTrue();
        assertThat(schemas.path("BehaviorProfile").at("/properties/settings/$ref").asText()).endsWith("BehaviorSettingsInput");
        assertThat(schemas.path("BehaviorSaveInput").path("required").size()).isEqualTo(5);
        assertThat(schemas.at("/BehaviorSuggestionJob/properties/result/properties/generationPlan/$ref").asText()).endsWith("BehaviorGenerationPlan");
        assertThat(schemas.at("/BehaviorInteractions/properties/PERSON_GREETING/$ref").asText()).endsWith("PersonGreeting");
        assertThat(schemas.at("/AssetManifest/properties/behavior/$ref").asText()).endsWith("BehaviorPlayback");
        var upload=root.path("paths").path("/v1/shelter-admin/dogs/{dogId}/photos").path("post");
        assertThat(upload.at("/requestBody/content/multipart~1form-data/encoding/metadata/contentType").asText()).isEqualTo("application/json");
        assertThat(schemas.path("PhotoUploadInput").at("/properties/file/format").asText()).isEqualTo("binary");
        assertThat(schemas.at("/StyledSeedExampleMetadata/required").toString()).contains("sourcePhotoSha256","expectedSeedHashes","assessment");
        var manifest=root.path("paths").path("/v1/dogs/{dogId}/assets").path("get");
        assertThat(manifest.at("/responses/200/content/application~1json/schema/$ref").asText()).endsWith("AssetManifestResponse");
        assertThat(schemas.path("AssetManifest").path("properties").has("animations")).isTrue();
        assertThat(schemas.path("AssetManifest").path("properties").has("quality")).isFalse();
        assertThat(schemas.at("/AssetManifest/properties/variants/properties/MAP_32/$ref").asText()).endsWith("MapPixelVariant");
        assertThat(schemas.at("/MapPixelVariant/properties/frameSize/properties/width/maximum").asInt()).isEqualTo(32);
        assertThat(schemas.at("/AssetAnimation/properties/frameCount/maximum").asInt()).isEqualTo(48);
        assertThat(root.path("paths").path("/v1/chat-sessions/{sessionId}/messages").path("post").path("responses").has("201")).isTrue();
        assertThat(root.path("paths").path("/v1/chat-sessions/{sessionId}/messages/{messageId}/reply").path("post").path("responses").has("201")).isTrue();
        var photos=root.path("paths").path("/v1/dogs/{dogId}/photos").path("get").path("responses");
        assertThat(photos.has("502") && photos.has("504")).isTrue();
    }
    @Test void documentationIsReadableWithoutOpeningProtectedApiRoutesOrPersistingTokens() throws Exception {
        mvc.perform(get("/swagger-ui.html")).andExpect(status().is3xxRedirection());
        mvc.perform(get("/swagger-ui/index.html")).andExpect(status().isOk());
        mvc.perform(get("/v3/api-docs.yaml")).andExpect(status().isOk());
        mvc.perform(get("/v3/api-docs/swagger-config")).andExpect(status().isOk())
            .andExpect(jsonPath("$.persistAuthorization").value(false));
        mvc.perform(get("/v1/me")).andExpect(status().isUnauthorized());
        mvc.perform(post("/v1/shelter-admin/dogs").contentType("application/json").content("{}"))
            .andExpect(status().isUnauthorized());
        mvc.perform(post("/v3/api-docs")).andExpect(status().isUnauthorized());
    }
    private JsonNode spec() throws Exception {
        var response=mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control","no-store")).andReturn().getResponse();
        return json.readTree(response.getContentAsString());
    }
    private void checkReferences(JsonNode node,JsonNode root) {
        if(node.isObject()) node.properties().forEach(e -> {
            if(e.getKey().equals("$ref") && e.getValue().asText().startsWith("#/"))
                assertThat(root.at(e.getValue().asText().substring(1)).isMissingNode()).as(e.getValue().asText()).isFalse();
            else checkReferences(e.getValue(),root);
        });
        else if(node.isArray()) node.forEach(n -> checkReferences(n,root));
    }
}
