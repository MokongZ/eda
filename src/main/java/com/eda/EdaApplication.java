package com.eda;

import com.eda.util.NetworkSanitizer;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Engineering Data Acquisition (EDA) — Generic multi-source acquisition service. */
@SpringBootApplication
@MapperScan("com.eda.persistence.mapper")
public class EdaApplication {

    public static void main(String[] args) {
        NetworkSanitizer.clearSystemSocksProxyIfNeeded();
        SpringApplication.run(EdaApplication.class, args);
    }
}
