package org.shelterconnect.api.importing;

import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import org.shelterconnect.api.management.PublicAnimalClient;

/** One durable control lease serializes discovery and all import stages across processes. */
@Repository
public class PublicImportStore {
    public record Work(UUID token,UUID permission,UUID subject,UUID scope,int limit,
        String animal,String stage,JsonNode source,ObjectNode checkpoint,UUID dog,UUID job) {}
    public record Scan(int page,LocalDate date) {}
    private final JdbcClient jdbc;private final JsonMapper json;private final TransactionTemplate tx;private final String provider;
    public PublicImportStore(JdbcClient jdbc,JsonMapper json,PlatformTransactionManager manager,org.shelterconnect.api.auth.SupabaseProperties auth) {
        this.provider=auth.providerKey();this.jdbc=jdbc;this.json=json;tx=new TransactionTemplate(manager);tx.setTimeout(10);
    }
    public Work claim() {
        return tx.execute(status->{
            UUID token=UUID.randomUUID();
            var settings=jdbc.sql("""
                UPDATE shelter.public_import_control SET lease_token=:token,lease_until=now()+interval '5 minutes'
                WHERE singleton AND enabled AND (lease_until IS NULL OR lease_until<now())
                RETURNING permission_id,daily_limit
                """).param("token",token).query((rs,n)->new Object[]{rs.getObject(1,UUID.class),rs.getInt(2)}).optional();
            if(settings.isEmpty())return null;
            UUID permission=(UUID)settings.get()[0];
            var identity=jdbc.sql("""
                SELECT a.auth_subject,p.shelter_id FROM shelter.asset_source_permissions p
                JOIN shelter.app_users a ON a.id=p.recorded_by AND a.disabled_at IS NULL
                JOIN shelter.shelter_memberships m ON m.user_id=a.id AND m.shelter_id=p.shelter_id
                  AND m.status='ACTIVE' AND m.role IN ('STAFF','MANAGER')
                WHERE p.id=:p AND p.revoked_at IS NULL AND p.source_kind='SHELTER'
                  AND p.source_key='public-api-auto-v1' AND p.derivatives_allowed AND p.pixellab_allowed AND NOT p.auto_generate
                  AND a.auth_subject ~ '^[0-9a-fA-F-]{36}$' AND a.auth_provider=:provider
                  AND EXISTS(SELECT 1 FROM shelter.shelters s WHERE s.id=p.shelter_id AND s.approval_status='APPROVED')
                """).param("p",permission,java.sql.Types.OTHER).param("provider",provider).query((rs,n)->new UUID[]{UUID.fromString(rs.getString(1)),rs.getObject(2,UUID.class)}).optional();
            if(identity.isEmpty()) {controlError(token,"IMPORT_PERMISSION_REQUIRED");release(token);return null;}
            var id=identity.get();
            var started=nextWork(token,id,(int)settings.get()[1],true);
            if(started.isPresent())return authorized(started.get(),permission,token);
            // A running animal finishes first. Before starting another one, periodically
            // look from today again so a multi-day backlog cannot hide new arrivals.
            jdbc.sql("""
                UPDATE shelter.public_import_control SET scan_anchor=(now() AT TIME ZONE 'Asia/Seoul')::date,
                  scan_date=(now() AT TIME ZONE 'Asia/Seoul')::date,page_no=1,next_scan_at=now(),
                  next_priority_refresh_at=now()+interval '6 hours'
                WHERE singleton AND (next_priority_refresh_at<=now() OR scan_date>scan_anchor)
                """).update();
            var pending=nextWork(token,id,(int)settings.get()[1],false);
            var horizon=jdbc.sql("SELECT scan_date,scan_anchor,next_scan_at<=now() due FROM shelter.public_import_control WHERE singleton")
                .query((rs,n)->new Object[]{rs.getDate(1).toLocalDate(),rs.getDate(2).toLocalDate(),rs.getBoolean(3)}).single();
            LocalDate date=(LocalDate)horizon[0],anchor=(LocalDate)horizon[1];
            boolean exhausted=date.isBefore(anchor.minusMonths(3));
            if(pending.isPresent() && (exhausted || pending.get().source().path("happenDt").asText()
                    .compareTo(date.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE))>=0))
                return authorized(pending.get(),permission,token);
            // An older queued animal cannot overtake an unscanned newer rescue date.
            return new Work(token,permission,id[0],id[1],(int)settings.get()[1],
                exhausted || !(boolean)horizon[2]?"WAIT":null,null,null,null,null,null);
        });
    }
    private Work authorized(Work work,UUID permission,UUID token) {
        if(!work.permission().equals(permission)) {
            controlError(token,"IMPORT_SCOPE_CHANGED");release(token);return null;
        }
        return work;
    }
    private Optional<Work> nextWork(UUID token,UUID[] identity,int limit,boolean started) {
        String predicate=started?"stage NOT IN ('DISCOVERED','PUBLISHED','SKIPPED','FAILED')":"stage='DISCOVERED'";
        String order=started?"created_at,animal_id":"(source_record->>'happenDt') DESC NULLS LAST,created_at,animal_id";
        return jdbc.sql("SELECT *,next_run_at<=now() due FROM shelter.public_import_items WHERE "+predicate+" ORDER BY "+order+" LIMIT 1")
            .query((rs,n)->new Work(token,rs.getObject("permission_id",UUID.class),identity[0],identity[1],limit,
                rs.getBoolean("due")?rs.getString("animal_id"):"WAIT",rs.getString("stage"),json.readTree(rs.getString("source_record")),
                (ObjectNode)json.readTree(rs.getString("checkpoint")),rs.getObject("dog_id",UUID.class),rs.getObject("job_id",UUID.class))).optional();
    }

    private void lock(Work w) {
        if(jdbc.sql("SELECT singleton FROM shelter.public_import_control WHERE enabled AND permission_id=:p AND lease_token=:t AND lease_until>now() FOR UPDATE")
            .param("t",w.token()).param("p",w.permission()).query(Boolean.class).optional().isEmpty())throw new IllegalStateException("IMPORT_LEASE_LOST");
    }
    public <T> T atomic(Work w,Supplier<T> action) {return tx.execute(status->{lock(w);return action.get();});}
    public void checkpoint(Work w,String stage,ObjectNode data,UUID dog,UUID job,String error,int delay) {
        atomic(w,()->{
            int changed=jdbc.sql("""
                UPDATE shelter.public_import_items SET stage=:s,checkpoint=CAST(:c AS jsonb),dog_id=:d,job_id=:j,
                    failure_code=:e,next_run_at=now()+make_interval(secs=>:delay),updated_at=now()
                WHERE animal_id=:a AND stage=:old AND permission_id=:p
                """).param("s",stage).param("c",data.toString()).param("d",dog,java.sql.Types.OTHER)
                .param("j",job,java.sql.Types.OTHER).param("e",error,java.sql.Types.VARCHAR).param("delay",delay)
                .param("a",w.animal()).param("old",w.stage()).param("p",w.permission()).update();
            if(changed!=1)throw new IllegalStateException("IMPORT_CHECKPOINT_CHANGED");
            if(!stage.equals(w.stage()) || error!=null)jdbc.sql("INSERT INTO shelter.public_import_events(animal_id,stage,code) VALUES(:a,:s,:c)")
                .param("a",w.animal()).param("s",stage).param("c",error,java.sql.Types.VARCHAR).update();
            return true;
        });
    }
    public Scan scan(Work w) {
        return atomic(w,()->{
            if(w.limit()>0 && jdbc.sql("SELECT count(*) FROM shelter.public_import_items WHERE created_at>=(date_trunc('day',now() AT TIME ZONE 'Asia/Seoul') AT TIME ZONE 'Asia/Seoul')")
                .query(Integer.class).single()>=w.limit())return null;
            var control=jdbc.sql("SELECT page_no,scan_date,scan_anchor,next_scan_at<=now() due FROM shelter.public_import_control WHERE singleton")
                .query((rs,n)->new Object[]{rs.getInt(1),rs.getDate(2).toLocalDate(),rs.getDate(3).toLocalDate(),rs.getBoolean(4)}).single();
            LocalDate date=(LocalDate)control[1];
            if(!(boolean)control[3] || date.isBefore(((LocalDate)control[2]).minusMonths(3)))return null;
            return new Scan((int)control[0],date);
        });
    }
    public void admit(Work w,Scan scan,PublicAnimalClient.Page page) {
        atomic(w,()->{
            int remaining=w.limit()==0?Integer.MAX_VALUE:w.limit()-jdbc.sql("SELECT count(*) FROM shelter.public_import_items WHERE created_at>=(date_trunc('day',now() AT TIME ZONE 'Asia/Seoul') AT TIME ZONE 'Asia/Seoul')")
                .query(Integer.class).single();boolean full=false;
            for(var row:page.records()) {
                if(remaining<=0){full=true;break;}
                String animal=row.path("desertionNo").asText();
                if(!scan.date().format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE).equals(row.path("happenDt").asText()))
                    throw new IllegalStateException("IMPORT_SOURCE_DATE_MISMATCH");
                remaining-=jdbc.sql("""
                    INSERT INTO shelter.public_import_items(animal_id,permission_id,source_record)
                    SELECT :a,:p,CAST(:r AS jsonb) WHERE NOT EXISTS(SELECT 1 FROM shelter.public_animal_sources WHERE animal_id=:a)
                      AND EXISTS(SELECT 1 FROM shelter.shelters WHERE public_care_reg_no=:care AND is_public AND approval_status='APPROVED')
                    ON CONFLICT(animal_id) DO NOTHING
                    """).param("a",animal).param("p",w.permission()).param("r",row.toString()).param("care",row.path("careRegNo").asText()).update();
            }
            LocalDate date=scan.date();int next=scan.page();
            if(!full) {if(page.more())next++;else {date=date.minusDays(1);next=1;}}
            jdbc.sql("UPDATE shelter.public_import_control SET scan_date=:d,page_no=:p,last_scan_at=now(),last_error=NULL,next_scan_at=now()+interval '30 seconds',updated_at=now() WHERE singleton")
                .param("d",date).param("p",next).update();return true;
        });
    }
    public void requirePublishableSource(Work w) {
        if(jdbc.sql("""
            SELECT a.dog_id FROM shelter.public_animal_sources a JOIN shelter.dogs d ON d.id=a.dog_id
            JOIN shelter.shelters s ON s.id=d.shelter_id
            WHERE a.dog_id=:d AND a.animal_id=:a AND a.care_reg_no=:c AND a.shelter_id=d.shelter_id
              AND a.sync_status='ACTIVE' AND a.last_error IS NULL AND a.checked_at>now()-interval '6 hours'
              AND s.is_public AND s.approval_status='APPROVED' FOR SHARE OF a,s
            """).param("d",w.dog()).param("a",w.animal()).param("c",w.source().path("careRegNo").asText())
            .query(UUID.class).optional().isEmpty())throw new IllegalStateException("IMPORT_SOURCE_REVIEW_REQUIRED");
    }
    public JsonNode status() {
        return json.readTree(jdbc.sql("""
            SELECT json_build_object(
              'control',(SELECT json_build_object('enabled',enabled,'dailyLimit',daily_limit,'dailyLimitUnlimited',daily_limit=0,'lastScanAt',last_scan_at,
                'nextScanAt',next_scan_at,'lastError',last_error,'scanDate',scan_date,'scanAnchor',scan_anchor,'nextPriorityRefreshAt',next_priority_refresh_at) FROM shelter.public_import_control WHERE singleton),
              'shelterSync',(SELECT json_build_object('lastSuccessAt',last_success_at,'nextRunAt',next_run_at,
                'lastError',last_error,'running',lease_until>now(),'result',result) FROM shelter.public_shelter_sync_control WHERE singleton),
              'stages',(SELECT coalesce(json_object_agg(stage,n),'{}'::json) FROM
                (SELECT stage,count(*) n FROM shelter.public_import_items GROUP BY stage) counts),
              'recent',(SELECT coalesce(json_agg(x),'[]'::json) FROM
                (SELECT animal_id,stage,dog_id,job_id,failure_code,updated_at FROM shelter.public_import_items ORDER BY updated_at DESC LIMIT 20) x))::text
            """).query(String.class).single());
    }
    public boolean lifecycleChanged(Work w) {
        return jdbc.sql("""
            SELECT NOT EXISTS(SELECT 1 FROM shelter.dogs d JOIN shelter.public_animal_sources a ON a.dog_id=d.id
              WHERE d.id=:d AND d.archived_at IS NULL AND NOT d.is_public AND d.adoption_status='PAUSED'
                AND d.updated_at=CAST(:version AS timestamptz) AND a.care_reg_no=:care
                AND a.sync_status NOT IN ('ENDED','MISSING','SHELTER_CHANGED'))
            """).param("d",w.dog()).param("version",w.checkpoint().path("registeredVersion").asText())
            .param("care",w.source().path("careRegNo").asText()).query(Boolean.class).single();
    }
    public boolean eligibleCare(String care) {return jdbc.sql("SELECT count(*) FROM shelter.shelters WHERE public_care_reg_no=:c AND is_public AND approval_status='APPROVED'").param("c",care).query(Integer.class).single()==1;}
    public boolean activeJobExists() {return jdbc.sql("SELECT count(*) FROM shelter.asset_jobs WHERE status IN ('QUEUED','RUNNING','OUTCOME_UNKNOWN')").query(Integer.class).single()>0;}
    public void pause(UUID token,String code) {
        jdbc.sql("UPDATE shelter.public_import_control SET enabled=false,last_error=:e,updated_at=now() WHERE lease_token=:t")
            .param("t",token).param("e",code).update();
    }
    public void controlError(UUID token,String code) {jdbc.sql("UPDATE shelter.public_import_control SET last_error=:e,page_no=1,next_scan_at=now()+interval '30 minutes',updated_at=now() WHERE lease_token=:t").param("e",code).param("t",token).update();}
    public void release(UUID token) {jdbc.sql("UPDATE shelter.public_import_control SET lease_token=NULL,lease_until=NULL WHERE lease_token=:t").param("t",token).update();}
}
