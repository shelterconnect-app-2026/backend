package org.shelterconnect.api.management;

import java.io.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PublicAnimalClientDateRangeTest {
    final String animal="442418202601187";
    final HttpClient http=mock(HttpClient.class);
    final Clock clock=Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"),ZoneId.of("Asia/Seoul"));
    final PublicAnimalClient client=new PublicAnimalClient("test-key",new JsonMapper(),http,clock);
    @SuppressWarnings("unchecked")
    void governmentResponds(String expectedStart,String expectedEnd) throws Exception {
        when(http.send(any(HttpRequest.class),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any())).thenAnswer(call->{
            var request=(HttpRequest)call.getArgument(0);
            boolean correct=request.uri().getRawQuery().contains("bgnde="+expectedStart)
                && request.uri().getRawQuery().contains("endde="+expectedEnd);
            // Observed government behavior: the same old protected dog is empty without explicit dates.
            String body=correct?"\"totalCount\":1,\"items\":{\"item\":{\"desertionNo\":\""+animal+"\",\"upKindCd\":\"417000\",\"careRegNo\":\"342418201300001\",\"processState\":\"보호중\"}}":"\"totalCount\":0,\"items\":\"\"";
            String payload="{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{"+body+"}}}";
            HttpResponse<InputStream> response=mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(200);
            when(response.body()).thenReturn(new ByteArrayInputStream(payload.getBytes(StandardCharsets.UTF_8)));
            return response;
        });
    }
    @Test void anOlderProtectedDogDoesNotBecomeMissingThroughTheDefaultDateWindow() throws Exception {
        governmentResponds("20260101","20261201");
        var found=client.lookup(animal,"20261015");
        assertThat(found).isNotNull();assertThat(found.path("processState").asText()).isEqualTo("보호중");
    }
    @Test void savedRescueYearWinsOverTheRegistrationYearInTheAnimalNumber() throws Exception {
        governmentResponds("20250101","20251231");
        assertThat(client.lookup(animal,"20251231")).isNotNull();
    }
    @Test void firstRegistrationAlsoUsesAnExplicitYearRange() throws Exception {
        governmentResponds("20260101","20261201");
        assertThat(client.fetch(animal)).isNotNull();
    }
    @Test void missingInvalidAndFutureRescueDatesNeverCountAsMissingOrMakeARequest() {
        for(String date:new String[]{null,"","invalid","20260230","20270101"})
            assertThatThrownBy(()->client.lookup(animal,date)).isInstanceOfSatisfying(ManagementException.class,
                failure->assertThat(failure.code).isEqualTo("PUBLIC_SOURCE_DATE_UNKNOWN"));
        verifyNoInteractions(http);
    }
    @Test void requestEndDateUsesTheGovernmentKoreanCalendar() throws Exception {
        var localMidnight=new PublicAnimalClient("test-key",new JsonMapper(),http,
            Clock.fixed(Instant.parse("2026-12-01T15:01:00Z"),ZoneId.of("Asia/Seoul")));
        governmentResponds("20260101","20261202");
        assertThat(localMidnight.lookup(animal,"20261015")).isNotNull();
    }
    @Test void protectedDiscoveryPinsThreeCalendarMonthsAndStillPaginatesPastOneHundred() throws Exception {
        when(http.send(any(HttpRequest.class),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any())).thenAnswer(call->{
            HttpRequest request=call.getArgument(0);String query=request.uri().getRawQuery();
            assertThat(query).contains("bgnde=20260901","endde=20261201","state=protect","care_reg_no=342418201300001","pageNo=101");
            String payload="{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"totalCount\":2001,\"pageNo\":101,\"numOfRows\":20,\"items\":{\"item\":{\"desertionNo\":\"442418202601187\",\"upKindCd\":\"417000\",\"careRegNo\":\"342418201300001\",\"happenDt\":\"20260901\",\"processState\":\"보호중\"}}}}}";
            HttpResponse<InputStream> response=mock(HttpResponse.class);when(response.statusCode()).thenReturn(200);
            when(response.body()).thenReturn(new ByteArrayInputStream(payload.getBytes(StandardCharsets.UTF_8)));return response;
        });
        var page=client.discoverProtected("342418201300001",LocalDate.of(2026,12,1),101);
        assertThat(page.records()).hasSize(1);assertThat(page.more()).isFalse();
        assertThat(page.records().getFirst().path("happenDt").asText()).isEqualTo("20260901");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"2026-01-01,20251001","2026-05-31,20260228","2024-05-31,20240229"})
    void discoveryUsesCalendarMonthsAcrossYearsAndLeapDays(String end,String expectedStart) throws Exception {
        var date=LocalDate.parse(end);var pinned=new PublicAnimalClient("key",new JsonMapper(),http,
            Clock.fixed(date.atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant(),ZoneId.of("Asia/Seoul")));
        when(http.send(any(HttpRequest.class),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any())).thenAnswer(call->{
            var request=(HttpRequest)call.getArgument(0);assertThat(request.uri().getRawQuery()).contains("bgnde="+expectedStart);
            String payload="{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"totalCount\":0,\"pageNo\":1,\"numOfRows\":20,\"items\":\"\"}}}";
            HttpResponse<InputStream> response=mock(HttpResponse.class);when(response.statusCode()).thenReturn(200);
            when(response.body()).thenReturn(new ByteArrayInputStream(payload.getBytes(StandardCharsets.UTF_8)));return response;
        });
        assertThat(pinned.discoverProtected("342418201300001",date,1).records()).isEmpty();
    }
    @Test @SuppressWarnings("unchecked") void nationalDiscoveryPinsBothDatesWithoutAShelterOrAssumedResultOrder() throws Exception {
        when(http.send(any(HttpRequest.class),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any())).thenAnswer(call->{
            var request=(HttpRequest)call.getArgument(0);var query=request.uri().getRawQuery();
            assertThat(query).contains("bgnde=20261130","endde=20261130","state=protect","upkind=417000","numOfRows=20").doesNotContain("care_reg_no");
            String payload="{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"totalCount\":0,\"pageNo\":1,\"numOfRows\":20,\"items\":\"\"}}}";
            HttpResponse<InputStream> response=mock(HttpResponse.class);when(response.statusCode()).thenReturn(200);
            when(response.body()).thenReturn(new ByteArrayInputStream(payload.getBytes(StandardCharsets.UTF_8)));return response;
        });
        assertThat(client.discoverProtectedOn(LocalDate.of(2026,11,30),1).records()).isEmpty();
    }
    @Test void futureNationalDatesAndNullLegacyShelterScopesAreRejectedBeforeAnyRequest() {
        assertThatThrownBy(()->client.discoverProtectedOn(LocalDate.of(2026,12,2),1)).isInstanceOf(ManagementException.class);
        assertThatThrownBy(()->client.discoverProtected(null,LocalDate.of(2026,12,1),1)).isInstanceOf(ManagementException.class);
        verifyNoInteractions(http);
    }

}
