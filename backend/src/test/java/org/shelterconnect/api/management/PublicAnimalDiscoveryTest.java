package org.shelterconnect.api.management;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.assertj.core.api.Assertions.*;

class PublicAnimalDiscoveryTest {
    final JsonMapper json=new JsonMapper();final PublicAnimalClient client=new PublicAnimalClient("",json);
    final LocalDate date=LocalDate.of(2026,12,3);final String care="342418201300001";
    ObjectNode payload() {
        var p=json.createObjectNode();p.withObject("/response/header").put("resultCode","00");
        var b=p.withObject("/response/body");b.put("pageNo",1).put("numOfRows",20).put("totalCount",1);
        b.withObject("/items").putArray("item").addObject().put("desertionNo","442418202601187").put("careRegNo",care)
            .put("upKindCd","417000").put("happenDt","20261202").put("processState","보호중").put("careOwnerNm","private");
        return p;
    }
    @Test void filtersPrivateFieldsAndAcceptsSuccessfulEmptyPages() {
        var p=payload();assertThat(client.parsePage(care,date.minusDays(7),date,1,p).records().getFirst().has("careOwnerNm")).isFalse();
        p.withObject("/response/body").put("totalCount",0).put("items","");
        assertThat(client.parsePage(care,date.minusDays(7),date,1,p).records()).isEmpty();
        p.withObject("/response/body").put("items","malformed");
        assertThatThrownBy(()->client.parsePage(care,date.minusDays(7),date,1,p)).isInstanceOf(ManagementException.class);
    }
    @Test void wrongShelterCatOutOfWindowDuplicateAndPartialPagesNeverAdvance() {
        for(String field:java.util.List.of("careRegNo","upKindCd","happenDt","desertionNo")) {
            var p=payload();((ObjectNode)p.at("/response/body/items/item/0")).put(field,"wrong");
            assertThatThrownBy(()->client.parsePage(care,date.minusDays(7),date,1,p)).isInstanceOf(ManagementException.class);
        }
        var p=payload();p.withObject("/response/body").put("totalCount",21);
        assertThatThrownBy(()->client.parsePage(care,date.minusDays(7),date,1,p)).isInstanceOf(ManagementException.class);
        var duplicate=payload();((tools.jackson.databind.node.ArrayNode)duplicate.at("/response/body/items/item")).add(duplicate.at("/response/body/items/item/0").deepCopy());
        assertThatThrownBy(()->client.parsePage(care,date.minusDays(7),date,1,duplicate)).isInstanceOf(ManagementException.class);
    }
    @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(strings={"종료(입양)","종료(반환)","종료(안락사)","종료(자연사)"})
    void endedAnimalsAreExcludedAndErrorResponsesNeverMeanAnEmptyPage(String ended) {
        var p=payload();((ObjectNode)p.at("/response/body/items/item/0")).put("processState",ended);
        assertThat(client.parsePage(care,date.minusDays(7),date,1,p).records()).isEmpty();
        p.withObject("/response/header").put("resultCode","22");
        assertThatThrownBy(()->client.parsePage(care,date.minusDays(7),date,1,p)).isInstanceOf(ManagementException.class);
    }
    @Test void nationalDayAcceptsDifferentSheltersButRejectsMalformedCareAndOtherRescueDates() {
        var p=payload();var rows=(tools.jackson.databind.node.ArrayNode)p.at("/response/body/items/item");
        rows.add(((ObjectNode)rows.get(0)).deepCopy().put("desertionNo","442418202601188").put("careRegNo","345468201200001"));
        p.withObject("/response/body").put("totalCount",2);
        assertThat(client.parsePage(null,date.minusDays(1),date.minusDays(1),1,p).records()).hasSize(2);
        ((ObjectNode)rows.get(1)).put("careRegNo","invalid");
        assertThatThrownBy(()->client.parsePage(null,date.minusDays(1),date.minusDays(1),1,p)).isInstanceOf(ManagementException.class);
        ((ObjectNode)rows.get(1)).put("careRegNo",care).put("happenDt","20261201");
        assertThatThrownBy(()->client.parsePage(null,date.minusDays(1),date.minusDays(1),1,p)).isInstanceOf(ManagementException.class);
    }

    @Test void capturedNationalSingleDayResponsesAcceptEmptyDaysAndEightDogsAcrossThreeShelters() throws Exception {
        var capture=json.readTree(getClass().getResourceAsStream("/public-animal/newest-national-days.json"));
        int count=0;var shelters=new java.util.HashSet<String>();
        for(var sample:capture.path("samples")) {
            var day=java.time.LocalDate.parse(sample.path("date").asText(),java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
            var page=client.parsePage(null,day,day,1,sample.path("payload"));
            assertThat(page.more()).isFalse();count+=page.records().size();
            for(var row:page.records())shelters.add(row.path("careRegNo").asText());
        }
        assertThat(count).isEqualTo(8);assertThat(shelters).hasSize(3);
    }

}
