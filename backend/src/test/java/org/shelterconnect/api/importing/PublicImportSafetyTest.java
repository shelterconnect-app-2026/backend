package org.shelterconnect.api.importing;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class PublicImportSafetyTest {
    @Test void onlyOfficialHttpsPhotoTargetsAreAllowedAndRedirectTargetsAreNeverAccepted() {
        assertThat(PublicImportPhotoClient.uri("http://openapi.animal.go.kr/openapi/service/rest/file?id=1").toString())
            .isEqualTo("https://openapi.animal.go.kr/openapi/service/rest/file?id=1");
        for(String url:java.util.List.of("https://localhost/photo","https://127.0.0.1/photo","file:///etc/passwd",
            "https://openapi.animal.go.kr.evil.test/photo","https://openapi.animal.go.kr@evil.test/photo",
            "https://openapi.animal.go.kr:443/photo","https://openapi.animal.go.kr/photo#fragment"))
            assertThatThrownBy(()->PublicImportPhotoClient.uri(url)).hasMessage("IMPORT_PHOTO_URL_INVALID");
    }
    @Test void restoredDatabaseRehearsalNeverRunsTheImporterWithAiAndAssetsDisabled() {
        var worker=org.mockito.Mockito.mock(PublicImportWorker.class);
        new PublicImportScheduler(worker,false,false,true,false,true).tick();
        org.mockito.Mockito.verifyNoInteractions(worker);
        new PublicImportScheduler(worker,true,true,true,true,true).tick();
        org.mockito.Mockito.verify(worker).tick();
    }
    @Test void errorsNeverPersistCredentialUrlsOrSqlMessages() {
        assertThat(PublicImportWorker.errorCode(new IllegalStateException("IMPORT_PHOTO_DOWNLOAD_FAILED"))).isEqualTo("IMPORT_PHOTO_DOWNLOAD_FAILED");
        assertThat(PublicImportWorker.errorCode(new RuntimeException("GET https://example/?secret=credential"))).isEqualTo("IMPORT_STAGE_FAILED");
        assertThat(PublicImportWorker.errorCode(new RuntimeException("SQL select private_value"))).isEqualTo("IMPORT_STAGE_FAILED");
    }
    @Test void onlyNewRegistrationsRequireTheInclusiveCurrentThreeMonthWindow() {
        var today=java.time.LocalDate.of(2027,1,31);var row=new tools.jackson.databind.json.JsonMapper().createObjectNode();
        for(String date:java.util.List.of("20261031","20270131"))
            assertThat(PublicImportWorker.inDiscoveryWindow(row.put("happenDt",date),today)).isTrue();
        for(String date:java.util.List.of("20261030","20270201","20260230","unknown"))
            assertThat(PublicImportWorker.inDiscoveryWindow(row.put("happenDt",date),today)).isFalse();
    }

}
