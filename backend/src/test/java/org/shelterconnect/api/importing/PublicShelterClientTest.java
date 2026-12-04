package org.shelterconnect.api.importing;

import java.io.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PublicShelterClientTest {
    final JsonMapper json=new JsonMapper();final HttpClient http=mock(HttpClient.class);
    final PublicShelterClient client=new PublicShelterClient("encoded%2Bkey%3D",json,http);
    JsonNode page(int total,int number,JsonNode rows) {
        var payload=json.createObjectNode();payload.putObject("response").putObject("header").put("resultCode","00");
        var body=payload.withObject("response").putObject("body").put("totalCount",total).put("pageNo",number).put("numOfRows",100);
        if(total==0)body.put("items","");else body.putObject("items").set("item",rows);
        return payload;
    }
    JsonNode row(String... pairs){var node=json.createObjectNode();for(int i=0;i<pairs.length;i+=2)node.put(pairs[i],pairs[i+1]);return node;}
    HttpResponse<InputStream> response(JsonNode payload) {
        HttpResponse<InputStream> response=mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);when(response.body()).thenReturn(new ByteArrayInputStream(json.writeValueAsBytes(payload)));return response;
    }
    void directory(boolean conflict) throws Exception {
        when(http.send(any(HttpRequest.class),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any())).thenAnswer(call->{
            HttpRequest req=call.getArgument(0);String uri=req.uri().toString();assertThat(uri).contains("serviceKey=encoded%2Bkey%3D");
            assertThat(req.uri().getHost()).isEqualTo("apis.data.go.kr");
            var rows=json.createArrayNode();
            if(uri.contains("/sido_v2"))rows.add(row("orgCd","6110000","orgdownNm","서울특별시"));
            else if(uri.contains("/sigungu_v2"))rows.add(row("uprCd","6110000","orgCd","3220000","orgdownNm","강남구"))
                .add(row("uprCd","6110000","orgCd","3230000","orgdownNm","강동구"));
            else rows.add(row("careRegNo","311322202600001","careNm",conflict && uri.contains("3230000")?"다른 이름":"공동 보호소"));
            return response(page(rows.size(),1,rows));
        });
    }
    @Test void traversesAllRegionsAndDeduplicatesSharedShelterByOfficialCode() throws Exception {
        directory(false);var result=client.fetchAll();
        assertThat(result.records()).hasSize(1);assertThat(result.sourceRows()).isEqualTo(2);
        assertThat(result.records().getFirst().path("jurisdictions")).hasSize(2);
        verify(http,times(4)).send(any(),any());
    }
    @Test void contradictoryNamesForOneCodeNeverSilentlyRenameIt() throws Exception {
        directory(true);assertThatThrownBy(client::fetchAll).hasMessage("PUBLIC_SHELTER_IDENTITY_CONFLICT");
    }
    @Test void traversesShelterPagesBeyondTheFirstHundred() throws Exception {
        when(http.send(any(HttpRequest.class),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any())).thenAnswer(call->{
            String uri=((HttpRequest)call.getArgument(0)).uri().toString();
            if(uri.contains("/sido_v2"))return response(page(1,1,row("orgCd","6110000","orgdownNm","서울특별시")));
            if(uri.contains("/sigungu_v2"))return response(page(1,1,row("uprCd","6110000","orgCd","3220000","orgdownNm","강남구")));
            int number=uri.contains("pageNo=2")?2:1;var rows=json.createArrayNode();
            for(int i=(number-1)*100;i<Math.min(number*100,101);i++)rows.add(row("careRegNo",String.format("%015d",311322202600001L+i),"careNm","보호소 "+i));
            return response(page(101,number,rows));
        });
        assertThat(client.fetchAll().records()).hasSize(101);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void provinceWideAndUnnamedVirtualJurisdictionsAreValidInTheActualDirectory(boolean provinceWide) throws Exception {
        when(http.send(any(HttpRequest.class),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any())).thenAnswer(call->{
            String uri=((HttpRequest)call.getArgument(0)).uri().toString();
            if(uri.contains("/sido_v2"))return response(page(1,1,row("orgCd","6110000","orgdownNm","서울특별시")));
            if(uri.contains("/sigungu_v2"))return response(page(1,1,provinceWide?row("orgCd","6110000","orgdownNm","서울특별시"):row("uprCd","6110000","orgCd","6119999")));
            assertThat(uri).contains("org_cd="+(provinceWide?"6110000":"6119999"),"upr_cd=6110000");
            return response(page(1,1,row("careRegNo","311322202600001","careNm","광역 보호소")));
        });
        assertThat(client.fetchAll().records()).hasSize(1);
    }
    @Test void partialPagesErrorsMissingCountsAndWrongPageNumbersAreNotSuccessfulEmptyDirectories() {
        var empty=page(0,1,json.createArrayNode());assertThat(client.parse(empty,1).rows()).isEmpty();
        var partial=page(101,1,json.createArrayNode().add(row("careRegNo","311322202600001")));
        assertThatThrownBy(()->client.parse(partial,1)).hasMessage("PUBLIC_SHELTER_UNAVAILABLE");
        for(String path:List.of("totalCount","pageNo","numOfRows")) {
            var invalid=empty.deepCopy();((tools.jackson.databind.node.ObjectNode)invalid.at("/response/body")).remove(path);
            assertThatThrownBy(()->client.parse(invalid,1)).hasMessage("PUBLIC_SHELTER_UNAVAILABLE");
        }
        assertThatThrownBy(()->client.parse(empty,2)).hasMessage("PUBLIC_SHELTER_UNAVAILABLE");
    }
    @Test void upstreamFailuresNeverExposeUrlsOrCredentialsAndBlankConfigurationDoesNotCallHttp() throws Exception {
        when(http.send(any(),any())).thenThrow(new IOException("https://upstream.invalid?serviceKey=secret"));
        assertThatThrownBy(client::fetchAll).hasMessage("PUBLIC_SHELTER_UNAVAILABLE").hasNoCause();
        reset(http);
        assertThatThrownBy(()->new PublicShelterClient("",json,http).fetchAll()).hasMessage("PUBLIC_SHELTER_NOT_CONFIGURED");
        verifyNoInteractions(http);
    }
    @Test void nationwideZeroAndWrongDistrictParentFailWithoutReturningAnySnapshot() throws Exception {
        var empty=response(page(0,1,json.createArrayNode()));
        when(http.send(any(),any())).thenReturn((HttpResponse)empty);
        assertThatThrownBy(client::fetchAll).hasMessage("PUBLIC_SHELTER_UNAVAILABLE");
        var upper=response(page(1,1,row("orgCd","6110000","orgdownNm","서울특별시")));
        var lower=response(page(1,1,row("uprCd","6260000","orgCd","3220000","orgdownNm","강남구")));
        when(http.send(any(),any())).thenReturn((HttpResponse)upper,(HttpResponse)lower);
        assertThatThrownBy(client::fetchAll).hasMessage("PUBLIC_SHELTER_UNAVAILABLE");
    }
}
