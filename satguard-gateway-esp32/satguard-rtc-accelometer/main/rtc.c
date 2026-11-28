#include <stdint.h>
#include <stdbool.h>

#include "rtc.h"

#include "driver/i2c.h"
#include "esp_err.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

#define TAG "RTC"

// I2C configuration
#define RTC_I2C_PORT I2C_NUM_1
#define RTC_SDA      GPIO_NUM_21
#define RTC_SCL      GPIO_NUM_22

#define RTC_ADDRESS  0x68

static uint8_t bcd_to_dec(uint8_t bcd)
{
    return ((bcd >> 4) * 10) + (bcd & 0x0F);
}

esp_err_t ds1307_init(void)
{
    i2c_config_t conf = {
        .mode = I2C_MODE_MASTER,
        .sda_io_num = RTC_SDA,
        .scl_io_num = RTC_SCL,
        .sda_pullup_en = GPIO_PULLUP_ENABLE,
        .scl_pullup_en = GPIO_PULLUP_ENABLE,
        .master.clk_speed = 100000
    };

    esp_err_t ret = i2c_param_config(RTC_I2C_PORT, &conf);

    if (ret != ESP_OK) {
        ESP_LOGE(TAG, "i2c_param_config: %s",
                 esp_err_to_name(ret));
        return ret;
    }

    ret = i2c_driver_install(
        RTC_I2C_PORT,
        I2C_MODE_MASTER,
        0,
        0,
        0
    );

    if (ret != ESP_OK) {
        ESP_LOGE(TAG, "i2c_driver_install: %s",
                 esp_err_to_name(ret));
        return ret;
    }

    ESP_LOGI(TAG, "I2C initialized");

    return ESP_OK;
}



esp_err_t rtc_get_datetime(struct tm *out)
{
    if (out == NULL) {
        return ESP_ERR_INVALID_ARG;
    }

    uint8_t reg = 0x00;
    uint8_t data[7];

    esp_err_t ret = i2c_master_write_read_device(
        RTC_I2C_PORT,
        RTC_ADDRESS,
        &reg,
        1,
        data,
        sizeof(data),
        pdMS_TO_TICKS(1000)
    );

    if (ret != ESP_OK) {
        return ret;
    }

    if (data[0] & 0x80) {
        ESP_LOGW(TAG, "RTC clock is stopped!");
        return ESP_FAIL;
    }

    uint8_t seconds = bcd_to_dec(data[0] & 0x7F);
    uint8_t minutes = bcd_to_dec(data[1] & 0x7F);
    uint8_t hours;

    if (data[2] & 0x40) {
        hours = bcd_to_dec(data[2] & 0x1F);

        bool pm = (data[2] & 0x20) != 0;

        if (pm && hours != 12)
            hours += 12;

        if (!pm && hours == 12)
            hours = 0;
    } else {
        hours = bcd_to_dec(data[2] & 0x3F);
    }

    uint8_t day = bcd_to_dec(data[4] & 0x3F);
    uint8_t month = bcd_to_dec(data[5] & 0x1F);
    uint16_t year = 2000 + bcd_to_dec(data[6]);

    out->tm_sec  = seconds;
    out->tm_min  = minutes;
    out->tm_hour = hours;
    out->tm_mday = day;
    out->tm_mon  = month - 1;
    out->tm_year = year - 1900;

    return ESP_OK;
}

esp_err_t rtc_read_time(void)
{
    uint8_t reg = 0x00;
    uint8_t data[7];

    esp_err_t ret = i2c_master_write_read_device(
        RTC_I2C_PORT,
        RTC_ADDRESS,
        &reg,
        1,
        data,
        sizeof(data),
        pdMS_TO_TICKS(1000)
    );

    if (ret != ESP_OK) {
        ESP_LOGE(TAG, "RTC read failed: %s",
                 esp_err_to_name(ret));
        return ret;
    }

    // Check Clock Halt bit
    if (data[0] & 0x80) {
        ESP_LOGW(TAG, "RTC clock is stopped!");
        return ESP_FAIL;
    }

    uint8_t seconds = bcd_to_dec(data[0] & 0x7F);
    uint8_t minutes = bcd_to_dec(data[1] & 0x7F);
    uint8_t hours;

    // 12-hour or 24-hour format
    if (data[2] & 0x40) {
        hours = bcd_to_dec(data[2] & 0x1F);

        bool pm = (data[2] & 0x20) != 0;

        if (pm && hours != 12)
            hours += 12;

        if (!pm && hours == 12)
            hours = 0;
    } else {
        hours = bcd_to_dec(data[2] & 0x3F);
    }

    uint8_t day = bcd_to_dec(data[4] & 0x3F);
    uint8_t month = bcd_to_dec(data[5] & 0x1F);
    uint16_t year = 2000 + bcd_to_dec(data[6]);

    ESP_LOGI(TAG,
             "RTC: %02u:%02u:%02u | Date: %02u.%02u.%04u",
             hours,
             minutes,
             seconds,
             day,
             month,
             year);

    return ESP_OK;
}


void rtc_i2c_scan(void)
{
    ESP_LOGI(TAG, "Starting I2C scan...");

    for (uint8_t addr = 1; addr < 127; addr++)
    {
        i2c_cmd_handle_t cmd = i2c_cmd_link_create();

        i2c_master_start(cmd);
        i2c_master_write_byte(
            cmd,
            (addr << 1) | I2C_MASTER_WRITE,
            true
        );
        i2c_master_stop(cmd);

        esp_err_t ret = i2c_master_cmd_begin(
            RTC_I2C_PORT,
            cmd,
            pdMS_TO_TICKS(50)
        );

        i2c_cmd_link_delete(cmd);

        if (ret == ESP_OK)
        {
            ESP_LOGI(TAG, "Found I2C device at 0x%02X", addr);
        }
    }

    ESP_LOGI(TAG, "I2C scan finished");
}

esp_err_t rtc_set_time(void)
{
    // 28.11.2026 16:00:00
    uint8_t data[] = {
        0x00, // Start register
        0x00, // Seconds
        0x00, // Minutes
        0x16, // Hours
        0x07, // Day of week
        0x28, // Day
        0x11, // Month
        0x26  // Year: 2026
    };

    return i2c_master_write_to_device(
        RTC_I2C_PORT,
        RTC_ADDRESS,
        data,
        sizeof(data),
        pdMS_TO_TICKS(1000)
    );

    
}