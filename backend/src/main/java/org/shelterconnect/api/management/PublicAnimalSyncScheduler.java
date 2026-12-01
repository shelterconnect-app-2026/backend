package org.shelterconnect.api.management;

import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.*;
import tools.jackson.databind.JsonNode;

@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="app.public-sync.enabled",havingValue="true",matchIfMissing=true)
public class PublicAnimalSyncScheduler {
    private static final Logger log=LoggerFactory.getLogger(PublicAnimalSyncScheduler.class);
    private final PublicAnimalClient client;
    private final PublicAnimalSyncStore store;
    public PublicAnimalSyncScheduler(PublicAnimalClient client,PublicAnimalSyncStore store) {this.client=client;this.store=store;}
    @Scheduled(fixedDelay=1000,initialDelay=60000,scheduler="publicAnimalSyncExecutor")
    public void tick() {
        if(!client.configured())return;
        try {
            var work=store.claim();if(work==null)return;
            JsonNode record=null;String error=null;
            try {
                record=client.lookup(work.animalId(),work.happenedOn());
                if(record!=null) {
                    String state=record.path("processState").asText();
                    if(!state.equals("보호중") && !state.equals("공고중") && !state.matches("종료\\([^()]{1,30}\\)"))
                        error="PUBLIC_SOURCE_UNKNOWN_STATE";
                }
            } catch(ManagementException failure) {error=failure.code;}
            catch(RuntimeException failure) {error="PUBLIC_SOURCE_UNAVAILABLE";}
            store.finish(work,record,error,Instant.now());
        } catch(RuntimeException failure) {
            // No credential-bearing URL, payload or exception text is logged.
            log.warn("Public animal sync tick interrupted; type={}",failure.getClass().getSimpleName());
        }
    }
    // Keep government HTTP polling off the asset/lesson scheduler.
    @org.springframework.context.annotation.Bean(name="taskScheduler")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean(name="taskScheduler")
    public org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler taskScheduler() {
        return new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
    }
    @org.springframework.context.annotation.Bean
    public org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler publicAnimalSyncExecutor() {
        var executor=new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
        executor.setPoolSize(1);executor.setThreadNamePrefix("public-animal-sync-");return executor;
    }
}
