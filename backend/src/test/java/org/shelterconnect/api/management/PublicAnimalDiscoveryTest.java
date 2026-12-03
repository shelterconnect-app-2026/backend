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
    @Test void endedAnimalsAreExcludedAndErrorResponsesNeverMeanAnEmptyPage() {
        var p=payload();((ObjectNode)p.at("/response/body/items/item/0")).put("processState","종료(입양)");
        assertThat(client.parsePage(care,date.minusDays(7),date,1,p).records()).isEmpty();
        p.withObject("/response/header").put("resultCode","22");
        assertThatThrownBy(()->client.parsePage(care,date.minusDays(7),date,1,p)).isInstanceOf(ManagementException.class);
    }
}
