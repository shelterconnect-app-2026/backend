package org.shelterconnect.api.management;

import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/** Short DB transactions surround, but never include, the government HTTP request. */
@Repository
public class PublicAnimalSyncStore {
    public record Work(UUID dogId,String animalId,String careRegNo,String happenedOn,UUID token,Instant linkedAt) {}
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    public PublicAnimalSyncStore(JdbcClient jdbc,PlatformTransactionManager manager) {
        this.jdbc=jdbc;tx=new TransactionTemplate(manager);tx.setTimeout(10);
    }
    public Work claim() {
        return tx.execute(status->jdbc.sql("""
            WITH candidate AS (
                SELECT a.dog_id FROM shelter.public_animal_sources a
                JOIN shelter.dogs d ON d.id=a.dog_id
                WHERE a.next_check_at<=now() AND d.archived_at IS NULL
                    AND (a.sync_lease_until IS NULL OR a.sync_lease_until<now())
                ORDER BY a.next_check_at,a.dog_id LIMIT 1 FOR UPDATE OF a SKIP LOCKED
            ) UPDATE shelter.public_animal_sources a SET sync_token=:token,sync_lease_until=now()+interval '2 minutes'
            FROM candidate c WHERE a.dog_id=c.dog_id
            RETURNING a.dog_id,a.animal_id,a.care_reg_no,a.source_record->>'happenDt',a.sync_token,a.linked_at
            """).param("token",UUID.randomUUID()).query((rs,n)->new Work(rs.getObject(1,UUID.class),
                rs.getString(2),rs.getString(3),rs.getString(4),rs.getObject(5,UUID.class),rs.getTimestamp(6).toInstant())).optional().orElse(null));
    }
    public void finish(Work work,JsonNode record,String error,Instant timestamp) {
        // PostgreSQL timestamptz stores microseconds. Normalize before comparing the
        // first absence with a later observation, including the exact 24-hour boundary.
        final Instant checked=timestamp.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        tx.executeWithoutResult(status->{
            // Registration/management also lock dog before source: preserve that lock order.
            var dogs=jdbc.sql("SELECT is_public,archived_at FROM shelter.dogs WHERE id=:dog FOR UPDATE")
                .param("dog",work.dogId()).query((rs,n)->new Object[]{rs.getBoolean(1),rs.getObject(2)}).list();
            if(dogs.isEmpty())return;
            var rows=jdbc.sql("SELECT sync_status,missing_count,missing_since,linked_at FROM shelter.public_animal_sources WHERE dog_id=:dog AND sync_token=:token AND sync_lease_until>now() FOR UPDATE")
                .param("dog",work.dogId()).param("token",work.token()).query((rs,n)->new Object[]{rs.getString(1),rs.getInt(2),
                    rs.getTimestamp(3)==null?null:rs.getTimestamp(3).toInstant(),rs.getTimestamp(4).toInstant()}).list();
            if(rows.isEmpty())return;
            var row=rows.getFirst();
            if(!work.linkedAt().equals(row[3]) || dogs.getFirst()[1]!=null) {
                release(work,checked.plusSeconds(60));return;
            }
            String state=(String)row[0],outcome,process=null;
            int missing=(int)row[1];Instant since=(Instant)row[2];
            boolean hide=false;
            if(error!=null) outcome="ERROR";
            else if(record==null) {
                missing++;if(since==null)since=checked;
                boolean confirmed=missing>=3 && !checked.isBefore(since.plus(Duration.ofHours(24)));
                if(confirmed){state="MISSING";hide=true;}
                outcome=confirmed?"MISSING":"MISSING_PENDING";
            } else {
                process=record.path("processState").asText();missing=0;since=null;
                if(process.startsWith("종료(")) {state="ENDED";hide=true;}
                else if(!work.careRegNo().equals(record.path("careRegNo").asText())) {state="SHELTER_CHANGED";hide=true;}
                else state="ACTIVE";
                outcome=state;
            }
            jdbc.sql("""
                UPDATE shelter.public_animal_sources SET sync_status=:state,checked_at=:checked,next_check_at=:next,
                    missing_count=:missing,missing_since=:since,last_error=:error,sync_token=NULL,sync_lease_until=NULL
                WHERE dog_id=:dog AND sync_token=:token
                """).param("state",state).param("checked",utc(checked))
                .param("next",utc(checked.plus(Duration.ofMinutes(error==null?360:30))))
                .param("missing",missing).param("since",utc(since)).param("error",error)
                .param("dog",work.dogId()).param("token",work.token()).update();
            if(record!=null && error==null) jdbc.sql("UPDATE shelter.public_animal_sources SET source_record=CAST(:record AS jsonb),fetched_at=:checked WHERE dog_id=:dog")
                .param("record",record.toString()).param("checked",utc(checked)).param("dog",work.dogId()).update();
            if(record!=null && error==null && work.careRegNo().equals(record.path("careRegNo").asText()))
                jdbc.sql("SELECT shelter.refresh_public_shelter_details(:dog)").param("dog",work.dogId()).query().singleRow();
            if(hide) jdbc.sql("UPDATE shelter.dogs SET is_public=false,adoption_status=CASE WHEN :preserve AND adoption_status='ADOPTED' THEN adoption_status ELSE :adoption END WHERE id=:dog")
                .param("adoption","종료(입양)".equals(process)?"ADOPTED":"PAUSED")
                .param("preserve",process==null || !process.startsWith("종료(")).param("dog",work.dogId()).update();
            jdbc.sql("""
                INSERT INTO shelter.public_animal_sync_events(dog_id,checked_at,outcome,process_state,missing_count,hidden,error_code)
                VALUES (:dog,:checked,:outcome,:process,:missing,:hidden,:error)
                """).param("dog",work.dogId()).param("checked",utc(checked)).param("outcome",outcome)
                .param("process",process).param("missing",missing).param("hidden",hide && (boolean)dogs.getFirst()[0])
                .param("error",error).update();
        });
    }
    private void release(Work work,Instant next) {
        jdbc.sql("UPDATE shelter.public_animal_sources SET sync_token=NULL,sync_lease_until=NULL,next_check_at=:next WHERE dog_id=:dog AND sync_token=:token")
            .param("next",utc(next)).param("dog",work.dogId()).param("token",work.token()).update();
    }
    private static OffsetDateTime utc(Instant instant) {return instant==null?null:instant.atOffset(ZoneOffset.UTC);}
}
