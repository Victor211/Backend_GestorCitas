package com.victor.appointmentmanager.api.modules.whatsapp.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(YCloudProperties.class)
public class YCloudConfig {
}
