package org.shelterconnect.api.importing;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Uses the already subscribed rescue API's region/shelter directory, not a new API subscription. */
@Component
public class PublicShelterClient {
    private static final String BASE="https://apis.data.go.kr/1543061/abandonmentPublicService_v2/";
    private final String key;private final JsonMapper json;private final HttpClient http;
    public record Snapshot(List<ObjectNode> records,int sourceRows) {}
    record Page(List<JsonNode> rows,boolean more,int total) {}
    public static class Unavailable extends RuntimeException {
        public Unavailable(String code){super(code);}
    }
    @org.springframework.beans.factory.annotation.Autowired
    public PublicShelterClient(@Value("${DATA_GO_KR_SERVICE_KEY:}") String key,JsonMapper json) {
        this(key,json,HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build());
    }
    PublicShelterClient(String key,JsonMapper json,HttpClient http){this.key=key;this.json=json;this.http=http;}
    public boolean configured(){return !key.isBlank();}
    public Snapshot fetchAll() {
        if(!configured())throw new Unavailable("PUBLIC_SHELTER_NOT_CONFIGURED");
        long deadline=System.nanoTime()+Duration.ofMinutes(10).toNanos();
        var records=new TreeMap<String,ObjectNode>();int sourceRows=0;
        var provinces=all("sido_v2",Map.of(),deadline);
        if(provinces.isEmpty())throw unavailable();
        var provinceIds=new HashSet<String>();
        for(var province:provinces) {
            String upper=code(province,"orgCd");if(!provinceIds.add(upper))throw unavailable();
            String upperName=text(province,"orgdownNm",100,true);
            var districtIds=new HashSet<String>();
            for(var district:all("sigungu_v2",Map.of("upr_cd",upper),deadline)) {
                String lower=code(district,"orgCd");
                String parent=district.path("uprCd").asText();
                // The live directory also returns the province itself without uprCd.
                if(!(upper.equals(parent) || parent.isBlank() && upper.equals(lower)) || !districtIds.add(lower))throw unavailable();
                // Some virtual jurisdictions (e.g. home foster care) omit their label.
                String lowerName=text(district,"orgdownNm",100,false);
                for(var row:all("shelter_v2",Map.of("upr_cd",upper,"org_cd",lower),deadline)) {
                    String care=row.path("careRegNo").asText();if(!care.matches("[0-9]{15}"))throw unavailable();
                    String name=text(row,"careNm",120,true);sourceRows++;
                    var normalized=records.get(care);
                    if(normalized==null) {
                        normalized=json.createObjectNode().put("careRegNo",care).put("careNm",name).put("orgNm",upperName);
                        normalized.putArray("jurisdictions");records.put(care,normalized);
                    } else if(!name.equals(normalized.path("careNm").asText())) {
                        // A contradictory directory cannot silently rename the same identity.
                        throw new Unavailable("PUBLIC_SHELTER_IDENTITY_CONFLICT");
                    }
                    var jurisdictions=normalized.withArray("jurisdictions");
                    var jurisdiction=json.createObjectNode().put("uprCd",upper).put("orgCd",lower)
                        .put("province",upperName).put("district",lowerName);
                    boolean duplicate=false;
                    for(var saved:jurisdictions)if(saved.equals(jurisdiction))duplicate=true;
                    if(!duplicate)jurisdictions.add(jurisdiction);
                }
            }
        }
        if(records.isEmpty())throw unavailable();
        return new Snapshot(List.copyOf(records.values()),sourceRows);
    }
    private String code(JsonNode row,String field){String value=row.path(field).asText();if(!value.matches("[0-9]{7}"))throw unavailable();return value;}
    private String text(JsonNode row,String field,int max,boolean required) {
        var node=row.path(field);String value=node.isString()?node.asText().strip():"";
        if(required && value.isBlank() || value.length()>max || value.codePoints().anyMatch(Character::isISOControl))throw unavailable();
        return value;
    }
    private List<JsonNode> all(String operation,Map<String,String> filters,long deadline) {
        var rows=new ArrayList<JsonNode>();int expected=-1;
        for(int page=1;;page++) {
            if(System.nanoTime()>deadline)throw new Unavailable("PUBLIC_SHELTER_SCAN_TIMEOUT");
            var batch=fetch(operation,filters,page);
            if(expected<0)expected=batch.total();
            if(batch.total()!=expected)throw new Unavailable("PUBLIC_SHELTER_DIRECTORY_CHANGED");
            rows.addAll(batch.rows());
            if(!batch.more()) {
                if(rows.size()!=expected)throw unavailable();
                return rows;
            }
        }
    }
    private Page fetch(String operation,Map<String,String> filters,int page) {
        if(!Set.of("sido_v2","sigungu_v2","shelter_v2").contains(operation) || page<1 || page>Integer.MAX_VALUE/100)throw unavailable();
        try {
            var query=new StringBuilder("?serviceKey=").append(URLEncoder.encode(URLDecoder.decode(key,StandardCharsets.UTF_8),StandardCharsets.UTF_8))
                .append("&_type=json&numOfRows=100&pageNo=").append(page);
            for(var filter:new TreeMap<>(filters).entrySet())query.append('&').append(filter.getKey()).append('=').append(filter.getValue());
            var request=HttpRequest.newBuilder(URI.create(BASE+operation+query)).timeout(Duration.ofSeconds(20)).GET().build();
            var response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
            try(var stream=response.body()) {
                if(response.statusCode()!=200)throw new Unavailable("PUBLIC_SHELTER_HTTP_"+response.statusCode());
                byte[] bytes=stream.readNBytes(1048577);if(bytes.length>1048576)throw unavailable();
                return parse(json.readTree(bytes),page);
            }
        } catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw unavailable();}
        catch(Unavailable known){throw known;}
        catch(Exception failure){throw unavailable();} // Never retain the credential-bearing request URI.
    }
    Page parse(JsonNode payload,int page) {
        var body=payload.at("/response/body");var count=body.path("totalCount");
        if(!"00".equals(payload.at("/response/header/resultCode").asText()) || !count.isIntegralNumber() || !count.canConvertToInt()
            || count.asInt()<0 || body.path("pageNo").asInt()!=page || body.path("numOfRows").asInt()!=100)throw unavailable();
        int total=count.asInt();var container=body.path("items");var items=container.path("item");
        boolean empty=container.isNull() || container.isString() && container.asText().isBlank()
            || container.isObject() && (container.isEmpty() || container.size()==1 && items.isArray() && items.isEmpty());
        if(total==0 && page==1 && empty)return new Page(List.of(),false,0);
        if(items.isObject())items=json.createArrayNode().add(items);
        if(!items.isArray() || items.isEmpty() || items.size()>100 || total<(page-1)*100+items.size()
            || page*100<total && items.size()!=100)throw unavailable();
        var rows=new ArrayList<JsonNode>();items.forEach(row->{if(!row.isObject())throw unavailable();rows.add(row);});
        return new Page(List.copyOf(rows),page*100<total,total);
    }
    private Unavailable unavailable(){return new Unavailable("PUBLIC_SHELTER_UNAVAILABLE");}
}
