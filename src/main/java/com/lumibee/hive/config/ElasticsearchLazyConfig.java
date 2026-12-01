package com.lumibee.hive.config;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.annotation.Configuration;

/**
 * 将 Elasticsearch 相关重型/外部连接 Bean 标记为延迟初始化，
 * 确保本机或生产环境未启动 Elasticsearch 时，核心博客与社区服务仍能正常启动。
 */
@Configuration
public class ElasticsearchLazyConfig implements BeanFactoryPostProcessor {

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
        markLazyIfPresent(beanFactory, "vectorStore");
    }

    private void markLazyIfPresent(ConfigurableListableBeanFactory beanFactory, String beanName) {
        if (beanFactory.containsBeanDefinition(beanName)) {
            BeanDefinition bd = beanFactory.getBeanDefinition(beanName);
            bd.setLazyInit(true);
        }
    }
}
