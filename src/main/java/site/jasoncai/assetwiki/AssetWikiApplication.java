package site.jasoncai.assetwiki;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.TimeZone;

/**
 * AssetWiki OS 启动入口：统一使用 UTC 时区，避免多地域部署时时间字段语义漂移。
 */
@SpringBootApplication
@EnableScheduling
@MapperScan("site.jasoncai.assetwiki.mapper")
public class AssetWikiApplication {

    public static void main(String[] args) {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(AssetWikiApplication.class, args);
    }
}
