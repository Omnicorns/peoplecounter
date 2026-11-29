package com.sarinah.peoplecounter.configuration;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.config.annotation.ContentNegotiationConfigurer;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final PenjagaSales penjagaSales;

    public WebConfig(PenjagaSales penjagaSales) {
        this.penjagaSales = penjagaSales;
    }

    /** Dashboard sales dan datanya hanya untuk yang sudah login -- lihat PenjagaSales. */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(penjagaSales).addPathPatterns(PenjagaSales.JALUR);
    }

    @Override
    public void configureContentNegotiation(ContentNegotiationConfigurer configurer) {
        configurer.mediaType("webmanifest", MediaType.valueOf("application/manifest+json"));
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/videos/**")
                .addResourceLocations("file:/home/tanto/static/videos/");
    }
}