idf_component_register(SRCS "main.c" "rtc.c" "adxl345.c"
                    INCLUDE_DIRS "." REQUIRES nvs_flash driver esp_driver_gpio esp_driver_spi esp_driver_gpio esp_driver_uart)
