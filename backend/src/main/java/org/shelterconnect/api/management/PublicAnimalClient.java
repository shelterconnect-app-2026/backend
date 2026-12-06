package org.shelterconnect.api.management;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Set;
import java.util.List;
import java.util.ArrayList;
import java.util.HashSet;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Only this fixed government endpoint supplies public shelter identities. */
@Component
public class PublicAnimalClient {
    private static final String ENDPOINT="https://apis.data.go.kr/1543061/abandonmentPublicService_v2/abandonmentPublic_v2";
    private static final Set<String> FIELDS=Set.of("desertionNo","happenDt","happenPlace","kindCd","kindNm",
        "upKindCd","colorCd","age","weight","noticeNo","noticeSdt","noticeEdt","popfile1","popfile2",
        "processState","sexCd","neuterYn","specialMark","careRegNo","careNm","careTel","careAddr","orgNm","updTm");
    private final String key; private final JsonMapper json;
    private final HttpClient http;
    private final Clock clock;
    @org.springframework.beans.factory.annotation.Autowired
    public PublicAnimalClient(@Value("${DATA_GO_KR_SERVICE_KEY:}") String key,JsonMapper json) {
        this(key,json,HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build(),Clock.system(ZoneId.of("Asia/Seoul")));
    }
    PublicAnimalClient(String key,JsonMapper json,HttpClient http,Clock clock) {
        this.key=key;this.json=json;this.http=http;this.clock=clock;
    }
    public boolean configured() { return !key.isBlank(); }
    public record Page(List<JsonNode> records,boolean more) {}
    /** A bounded page from an explicitly approved shelter, with a pinned date window. */
    public Page discover(String care,LocalDate start,LocalDate end,int page) {
        if(care==null || start==null || end==null || start.isBefore(end.minusDays(31)))throw unavailable();
        return discoverRange(care,start,end,page);
    }
    /** Pin a calendar-three-month window; very old start dates can silently return no data. */
    public Page discoverProtected(String care,LocalDate end,int page) {
        if(care==null || end==null)throw unavailable();
        return discoverRange(care,end.minusMonths(3),end,page);
    }
    /** A single national rescue date makes priority independent of shelter/page ordering. */
    public Page discoverProtectedOn(LocalDate date,int page) {
        if(date==null)throw unavailable();
        return discoverRange(null,date,date,page);
    }
    private Page discoverRange(String care,LocalDate start,LocalDate end,int page) {
        requireKey();
        if(care!=null && !care.matches("[0-9]{15}") || start==null || end==null || start.isAfter(end)
            || end.isAfter(LocalDate.now(clock)) || page<1 || page>Integer.MAX_VALUE/20)
            throw unavailable();
        String query="?serviceKey="+URLEncoder.encode(URLDecoder.decode(key,StandardCharsets.UTF_8),StandardCharsets.UTF_8)
            +"&upkind=417000&state=protect"+(care==null?"":"&care_reg_no="+care)+"&pageNo="+page+"&numOfRows=20&_type=json"
            +"&bgnde="+start.format(DateTimeFormatter.BASIC_ISO_DATE)+"&endde="+end.format(DateTimeFormatter.BASIC_ISO_DATE);
        try {
            var request=HttpRequest.newBuilder(URI.create(ENDPOINT+query)).timeout(Duration.ofSeconds(30)).GET().build();
            var response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
            try(var stream=response.body()) {
                byte[] bytes=stream.readNBytes(262145);
                if(response.statusCode()!=200 || bytes.length>262144)throw unavailable();
                return parsePage(care,start,end,page,json.readTree(bytes));
            }
        } catch(InterruptedException interrupted) {Thread.currentThread().interrupt();throw unavailable();}
        catch(Exception failure) {throw unavailable();}
    }
    Page parsePage(String care,LocalDate start,LocalDate end,int page,JsonNode payload) {
        var body=payload.at("/response/body");
        if(!"00".equals(payload.at("/response/header/resultCode").asText()) || !body.path("totalCount").isIntegralNumber()
            || body.path("totalCount").asInt()<0 || body.path("pageNo").asInt()!=page || body.path("numOfRows").asInt()!=20)
            throw unavailable();
        int total=body.path("totalCount").asInt();
        var items=body.path("items").path("item");
        var container=body.path("items");
        boolean empty=container.isNull() || container.isString() && container.asText().isBlank()
            || container.isObject() && (container.isEmpty() || container.size()==1 && items.isArray() && items.isEmpty());
        if(total==0 && empty)return new Page(List.of(),false);
        if(items.isObject())items=json.createArrayNode().add(items);
        if(!items.isArray() || items.isEmpty() || items.size()>20 || total<(page-1)*20+items.size())throw unavailable();
        var rows=new ArrayList<JsonNode>();var ids=new HashSet<String>();
        for(var item:items) {
            String id=item.path("desertionNo").asText();
            if(!id.matches("[0-9]{15}") || !ids.add(id) || !item.path("careRegNo").asText().matches("[0-9]{15}")
                || care!=null && !care.equals(item.path("careRegNo").asText())
                || !"417000".equals(item.path("upKindCd").asText()))throw unavailable();
            LocalDate date;
            try {date=LocalDate.parse(item.path("happenDt").asText(),DateTimeFormatter.BASIC_ISO_DATE);}
            catch(RuntimeException invalid) {throw unavailable();}
            if(date.isBefore(start) || date.isAfter(end))throw unavailable();
            if(!Set.of("보호중","공고중").contains(item.path("processState").asText()))continue;
            var row=json.createObjectNode();for(String field:FIELDS)if(item.has(field))row.set(field,item.get(field));
            rows.add(row);
        }
        boolean more=page*20<total;
        if(more && items.size()!=20)throw unavailable();
        return new Page(List.copyOf(rows),more);
    }
    public JsonNode fetch(String animalId) {
        var record=lookup(animalId);
        if(record==null) throw unavailable();
        return record;
    }
    /** null means a successful, explicitly empty exact-ID response; failures always throw. */
    public JsonNode lookup(String animalId) {
        requireKey();
        if(animalId==null || !animalId.matches("[0-9]{15}"))throw unknownDate();
        // Initial registration has no saved record yet; the public animal number includes its year.
        return lookupYear(animalId,Integer.parseInt(animalId.substring(6,10)));
    }
    /** Poll using the saved rescue date, not the API's implicit recent-date window. */
    public JsonNode lookup(String animalId,String happenedOn) {
        requireKey();
        LocalDate happened;
        try {
            if(happenedOn==null || !happenedOn.matches("[0-9]{8}"))throw unknownDate();
            happened=LocalDate.parse(happenedOn,DateTimeFormatter.BASIC_ISO_DATE);
        } catch(RuntimeException invalid) {throw unknownDate();}
        if(happened.isAfter(LocalDate.now(clock)))throw unknownDate();
        return lookupYear(animalId,happened.getYear());
    }
    private void requireKey() {
        if(key.isBlank())throw new ManagementException(503,"PUBLIC_SOURCE_NOT_CONFIGURED","공공 데이터 연결 설정이 필요해요.");
    }
    private JsonNode lookupYear(String animalId,int year) {
        LocalDate today=LocalDate.now(clock);
        if(animalId==null || !animalId.matches("[0-9]{15}") || year<1900 || year>today.getYear())throw unknownDate();
        LocalDate start=LocalDate.of(year,1,1),end=LocalDate.of(year,12,31);
        if(end.isAfter(today))end=today;
        try {
            String query="?serviceKey="+URLEncoder.encode(URLDecoder.decode(key,StandardCharsets.UTF_8),StandardCharsets.UTF_8)
                +"&desertion_no="+animalId+"&pageNo=1&numOfRows=5&_type=json"
                +"&bgnde="+start.format(DateTimeFormatter.BASIC_ISO_DATE)+"&endde="+end.format(DateTimeFormatter.BASIC_ISO_DATE);
            var request=HttpRequest.newBuilder(URI.create(ENDPOINT+query)).timeout(Duration.ofSeconds(30)).GET().build();
            var response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
            try(var stream=response.body()) {
                if(response.statusCode()!=200) throw new IllegalStateException();
                byte[] bytes=stream.readNBytes(262145);
                if(bytes.length>262144) throw new IllegalStateException();
                return parseLookup(animalId,json.readTree(bytes));
            }
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();throw unavailable();
        } catch(Exception failure) {
            // Never retain the credential-bearing URL in an exception or log.
            throw unavailable();
        }
    }
    JsonNode parseLookup(String animalId,JsonNode payload) {
        if(!"00".equals(payload.at("/response/header/resultCode").asText())) throw unavailable();
        var body=payload.at("/response/body");
        var count=body.path("totalCount");
        var items=body.path("items");
        boolean empty=items.isNull() || (items.isString() && items.asText().isBlank())
            || (items.isObject() && (items.isEmpty() || (items.size()==1 && items.path("item").isArray() && items.path("item").isEmpty())));
        // Missing/malformed counts, partial pages or unrelated records must never hide a dog.
        if(count.isIntegralNumber() && count.asInt()==0 && empty) return null;
        return parse(animalId,payload);
    }
    JsonNode parse(String animalId,JsonNode payload) {
        if(!"00".equals(payload.at("/response/header/resultCode").asText())) throw unavailable();
        var items=payload.at("/response/body/items/item");
        if(items.isObject()) items=json.createArrayNode().add(items);
        JsonNode match=null;
        for(var item:items) if(animalId.equals(item.path("desertionNo").asText())) {
            if(match!=null) throw unavailable();match=item;
        }
        if(match==null || !"417000".equals(match.path("upKindCd").asText()) || !match.path("careRegNo").asText().matches("[0-9]{15}")) throw unavailable();
        var result=json.createObjectNode();
        for(String field:FIELDS) if(match.has(field)) result.set(field,match.get(field));
        return result;
    }
    private ManagementException unknownDate() {return new ManagementException(502,"PUBLIC_SOURCE_DATE_UNKNOWN","공공 동물의 구조 날짜를 확인해야 해요.");}
    private ManagementException unavailable() { return new ManagementException(502,"PUBLIC_SOURCE_UNAVAILABLE","공공 동물 정보를 확인하지 못했어요."); }
}
