package org.shelterconnect.api.importing;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.shelterconnect.api.auth.SupabaseProperties;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class PublicShelterStore {
    private final JdbcClient jdbc;private final JsonMapper json;private final String provider;
    public PublicShelterStore(JdbcClient jdbc,JsonMapper json,SupabaseProperties auth){this.jdbc=jdbc;this.json=json;provider=auth.providerKey();}
    public UUID claim() {
        UUID token=UUID.randomUUID();
        return jdbc.sql("""
            UPDATE shelter.public_shelter_sync_control SET lease_token=:t,lease_until=now()+interval '15 minutes'
            WHERE singleton AND next_run_at<=now() AND (lease_until IS NULL OR lease_until<now())
              AND EXISTS(SELECT 1 FROM shelter.public_import_control c
                JOIN shelter.asset_source_permissions p ON p.id=c.permission_id
                JOIN shelter.app_users a ON a.id=p.recorded_by
                JOIN shelter.shelter_memberships m ON m.user_id=a.id AND m.shelter_id=p.shelter_id
                JOIN shelter.shelters s ON s.id=p.shelter_id
                WHERE c.singleton AND c.enabled AND p.revoked_at IS NULL AND p.source_kind='SHELTER'
                  AND p.source_key='public-api-auto-v1' AND p.derivatives_allowed AND p.pixellab_allowed AND NOT p.auto_generate
                  AND a.disabled_at IS NULL AND a.auth_provider=:provider AND a.auth_subject ~ '^[0-9a-fA-F-]{36}$'
                  AND m.status='ACTIVE' AND m.role IN ('STAFF','MANAGER') AND s.approval_status='APPROVED')
            RETURNING lease_token
            """).param("t",token).param("provider",provider).query(UUID.class).optional().orElse(null);
    }
    public JsonNode finish(UUID token,PublicShelterClient.Snapshot snapshot) {
        return json.readTree(jdbc.sql("SELECT shelter.refresh_public_shelters(:t,:provider,CAST(:rows AS jsonb))::text")
            .param("t",token).param("provider",provider).param("rows",json.writeValueAsString(snapshot.records())).query(String.class).single());
    }
    public void fail(UUID token,String code) {
        int delay=code.matches("PUBLIC_SHELTER_HTTP_(401|403|429)")?86400:1800;
        jdbc.sql("""
            UPDATE shelter.public_shelter_sync_control SET last_error=:e,next_run_at=now()+make_interval(secs=>:delay),
              lease_token=NULL,lease_until=NULL WHERE singleton AND lease_token=:t
            """).param("t",token).param("e",code).param("delay",delay).update();
    }
}
