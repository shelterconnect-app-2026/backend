package org.shelterconnect.api.importing;

import org.slf4j.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.annotation.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="app.public-import.enabled",havingValue="true")
public class PublicImportScheduler {
    private static final Logger log=LoggerFactory.getLogger(PublicImportScheduler.class);
    private final PublicImportWorker worker;private final boolean ready;
    public PublicImportScheduler(PublicImportWorker worker,
        @org.springframework.beans.factory.annotation.Value("${app.assets.enabled:false}") boolean assets,
        @org.springframework.beans.factory.annotation.Value("${app.assets.worker-enabled:false}") boolean assetWorker,
        @org.springframework.beans.factory.annotation.Value("${app.assets.visual-warnings-only:true}") boolean warnings,
        @org.springframework.beans.factory.annotation.Value("${app.ai.enabled:false}") boolean ai,
        @org.springframework.beans.factory.annotation.Value("${app.public-sync.enabled:true}") boolean sync) {
        ready=assets && assetWorker && warnings && ai && sync;
        this.worker=worker;
    }
    @Scheduled(fixedDelay=5000,initialDelay=60000,scheduler="publicImportExecutor")
    public void tick(){if(!ready)return;try{worker.tick();}catch(RuntimeException failure){log.warn("Public import tick interrupted; type={}",failure.getClass().getSimpleName());}}
    @Bean public ThreadPoolTaskScheduler publicImportExecutor(){var executor=new ThreadPoolTaskScheduler();executor.setPoolSize(1);executor.setThreadNamePrefix("public-import-");return executor;}
}
