package com.cayleywcs;

import com.cayleywcs.auth.LoginReleaseCheck;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@MapperScan("com.cayleywcs.**.mapper")
public class CayleyWcsApplication {

    public static void main(String[] args) {
        if (LoginReleaseCheck.requested(args)) {
            int result = LoginReleaseCheck.run(args, System.in, System.out, System.err);
            if (result != 0) System.exit(result);
            return;
        }
        SpringApplication.run(CayleyWcsApplication.class, args);
    }
}
