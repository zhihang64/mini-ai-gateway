package com.zhihang.aigateway.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

@Configuration
@MapperScan("com.zhihang.aigateway.mapper")
public class MybatisConfig {
}
