package site.jasoncai.assetwiki.common;

import net.ttddyy.dsproxy.ExecutionInfo;
import net.ttddyy.dsproxy.QueryInfo;
import net.ttddyy.dsproxy.listener.QueryExecutionListener;
import net.ttddyy.dsproxy.support.ProxyDataSource;
import net.ttddyy.dsproxy.support.ProxyDataSourceBuilder;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.util.List;

/** 为所有 DataSource 包一层 datasource-proxy，统一记录 JDBC 执行次数与 SQL 预览。 */
@Configuration
public class DataSourceProxyConfig {

    @Bean
    public static BeanPostProcessor dataSourceProxyBeanPostProcessor() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                if (bean instanceof DataSource dataSource && !(bean instanceof ProxyDataSource)) {
                    return ProxyDataSourceBuilder.create(dataSource)
                            .name("AssetWikiDSProxy")
                            .listener(new SqlCountingListener())
                            .build();
                }
                return bean;
            }
        };
    }

    private static final class SqlCountingListener implements QueryExecutionListener {
        @Override
        public void beforeQuery(ExecutionInfo execInfo, List<QueryInfo> queryInfoList) {
            // no-op
        }

        @Override
        public void afterQuery(ExecutionInfo execInfo, List<QueryInfo> queryInfoList) {
            if (queryInfoList == null || queryInfoList.isEmpty()) {
                SqlCountHolder.recordQuery("UNKNOWN");
                return;
            }
            // 一次 JDBC 执行（包括 executeBatch）计为 1 次 SQL，并记录第一条 SQL 预览
            SqlCountHolder.recordQuery(queryInfoList.getFirst().getQuery());
        }
    }
}
