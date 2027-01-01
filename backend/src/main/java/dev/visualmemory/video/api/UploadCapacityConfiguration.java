package dev.visualmemory.video.api;

import dev.visualmemory.shared.api.FilterOrder;
import dev.visualmemory.video.application.UploadCapacity;
import jakarta.servlet.MultipartConfigElement;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.multipart.MultipartResolver;

/** Registers {@link UploadCapacityFilter} behind the checks that may refuse a request for other reasons. */
@Configuration(proxyBeanMethods = false)
class UploadCapacityConfiguration {

    @Bean
    FilterRegistrationBean<UploadCapacityFilter> uploadCapacityFilter(
            UploadCapacity capacity, MultipartResolver multipartResolver, MultipartConfigElement limits) {
        UploadCapacityFilter filter = new UploadCapacityFilter(capacity, multipartResolver, limits.getMaxRequestSize());
        FilterRegistrationBean<UploadCapacityFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setOrder(FilterOrder.UPLOAD_CAPACITY);
        return registration;
    }
}
