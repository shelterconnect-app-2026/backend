package org.shelterconnect.api.importing;

import org.slf4j.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.annotation.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name={"app.public-import.enabled","app.public-shelter-sync.enabled"},havingValue="true")
public class PublicShelterScheduler {
    private static final Logger log=LoggerFactory.getLogger(PublicShelterScheduler.class);
    private final PublicShelterSync worker;private final boolean ready;
    public PublicShelterScheduler(PublicShelterSync worker,
        @org.springframework.beans.factory.annotation.Value("${app.assets.enabled:false}") boolean assets,
        @org.springframework.beans.factory.annotation.Value("${app.assets.worker-enabled:false}") boolean assetWorker) {
        this.worker=worker;ready=assets && assetWorker;
    }
    @Scheduled(fixedDelay=60000,initialDelay=10000,scheduler="publicShelterExecutor")
    public void tick(){if(!ready)return;try{worker.tick();}catch(RuntimeException failure){log.warn("Public shelter tick interrupted; type={}",failure.getClass().getSimpleName());}}
    @Bean public ThreadPoolTaskScheduler publicShelterExecutor(){var executor=new ThreadPoolTaskScheduler();executor.setPoolSize(1);executor.setThreadNamePrefix("public-shelter-");return executor;}
}
