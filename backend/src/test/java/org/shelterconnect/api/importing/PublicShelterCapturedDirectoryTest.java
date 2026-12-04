package org.shelterconnect.api.importing;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Opt-in replay of the operator's complete read-only government capture; no live key/network. */
@EnabledIfEnvironmentVariable(named="PUBLIC_SHELTER_CAPTURE",matches=".+")
class PublicShelterCapturedDirectoryTest {
    @Test void realCapturedNationwideResponsesTraverseTheProductionClientWithoutDroppingShelters() throws Exception {
        var json=new JsonMapper();var capture=json.readTree(Files.readString(Path.of(System.getenv("PUBLIC_SHELTER_CAPTURE"))));
        assertThat(capture.path("phase").asText()).isEqualTo("complete");
        var recorded=new HashMap<String,JsonNode>();
        for(var entry:capture.path("responses")) {
            var filters=new TreeMap<String,String>();entry.path("filters").properties().forEach(e->filters.put(e.getKey(),e.getValue().asText()));
            String key=entry.path("operation").asText()+filters+":"+entry.path("page").asInt();
            assertThat(recorded.put(key,entry.path("payload"))).isNull();
        }
        int count=recorded.size();var http=mock(HttpClient.class);
        when(http.send(any(HttpRequest.class),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any())).thenAnswer(call->{
            URI uri=((HttpRequest)call.getArgument(0)).uri();var query=new HashMap<String,String>();
            for(String part:uri.getRawQuery().split("&")){String[] pair=part.split("=",2);query.put(pair[0],URLDecoder.decode(pair[1],StandardCharsets.UTF_8));}
            var filters=new TreeMap<String,String>();for(String key:List.of("upr_cd","org_cd"))if(query.containsKey(key))filters.put(key,query.get(key));
            String operation=uri.getPath().substring(uri.getPath().lastIndexOf('/')+1);
            var saved=recorded.remove(operation+filters+":"+query.get("pageNo"));assertThat(saved).isNotNull();
            var payload=json.createObjectNode();var responseNode=payload.putObject("response");responseNode.set("header",saved.path("header"));
            var body=responseNode.putObject("body").put("totalCount",saved.path("total").asInt()).put("pageNo",saved.path("page").asInt()).put("numOfRows",saved.path("page_size").asInt());
            if(saved.path("rows").isEmpty())body.put("items","");else body.putObject("items").set("item",saved.path("rows"));
            HttpResponse<InputStream> response=mock(HttpResponse.class);when(response.statusCode()).thenReturn(200);
            when(response.body()).thenReturn(new ByteArrayInputStream(json.writeValueAsBytes(payload)));return response;
        });
        var snapshot=new PublicShelterClient("offline-key",json,http).fetchAll();
        assertThat(snapshot.records()).hasSize(capture.path("distinct_shelters").asInt());
        assertThat(snapshot.sourceRows()).isEqualTo(capture.path("rows").asInt());
        assertThat(recorded).isEmpty();verify(http,times(count)).send(any(),any());
        Files.writeString(Path.of(System.getenv("PUBLIC_SHELTER_CAPTURE")).resolveSibling("normalized-shelters.json"),json.writeValueAsString(snapshot.records()));
    }
}
