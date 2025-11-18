package com.distributed.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;

/**
 * Creates two DataSource beans: mysqlDataSource and postgresDataSource.
 * Configuration values are read from application.properties.
 *
 * Example application.properties keys:
 * spring.datasource.mysql.url=jdbc:mysql://localhost:3306/node_mysql_db?useSSL=false&serverTimezone=UTC
 * spring.datasource.mysql.username=root
 * spring.datasource.mysql.password=root
 *
 * spring.datasource.postgres.url=jdbc:postgresql://localhost:5432/node_pg_db
 * spring.datasource.postgres.username=postgres
 * spring.datasource.postgres.password=1111
 */
@Configuration
public class DbConfig {

    @Value("${spring.datasource.mysql.url:jdbc:mysql://localhost:3306/node_mysql_db?useSSL=false&serverTimezone=UTC}")
    private String mysqlUrl;

    @Value("${spring.datasource.mysql.username:root}")
    private String mysqlUser;

    @Value("${spring.datasource.mysql.password:root}")
    private String mysqlPass;

    @Value("${spring.datasource.postgres.url:jdbc:postgresql://localhost:5432/node_pg_db}")
    private String pgUrl;

    @Value("${spring.datasource.postgres.username:postgres}")
    private String pgUser;

    @Value("${spring.datasource.postgres.password:1111}")
    private String pgPass;

    @Bean(name = "mysqlDataSource")
    public DataSource mysqlDataSource() {
        return DataSourceBuilder.create()
                .url(mysqlUrl)
                .username(mysqlUser)
                .password(mysqlPass)
                // driver class optional; most starter configurations auto-detect
                .driverClassName("com.mysql.cj.jdbc.Driver")
                .build();
    }

    @Bean(name = "postgresDataSource")
    public DataSource postgresDataSource() {
        return DataSourceBuilder.create()
                .url(pgUrl)
                .username(pgUser)
                .password(pgPass)
                .driverClassName("org.postgresql.Driver")
                .build();
    }
}
