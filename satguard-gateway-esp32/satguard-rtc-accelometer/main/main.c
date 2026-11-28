

/*
 * Project: GNSS-Based RTC Synchronization and Anti-Spoofing System
 *
 * Description:
 * This firmware runs on the Main ESP32 board. It receives GNSS date
 * and UTC time from the GNSS ESP32, reads the current time from the
 * DS1307 RTC, compares the two timestamps, and controls a relay
 * according to the detected time difference.
 *
 * Main Functions:
 * - relay_init(): Initializes the relay GPIO and sets its initial state.
 * - init_uart(): Configures UART1 for communication with the GNSS ESP32.
 * - process_link_line(): Parses received GNSS date and time, reads the
 *   RTC time, calculates the time difference, and controls the relay.
 * - rtc_get_datetime(): Reads the date and time from the DS1307 RTC.
 * - app_main(): Initializes system peripherals and continuously receives
 *   GNSS data while monitoring the RTC and relay.
 *
 * Communication:
 * - GNSS ESP32: UART1, 115200 baud.
 * - RTC DS1307: I2C1.
 *
 *
 * The relay is used to interrupt the UART communication link when
 * the detected time difference exceeds the configured threshold.
 */



#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <time.h>

#include "esp_log.h"
#include "esp_err.h"
#include "driver/uart.h"
#include "driver/gpio.h"

#include "adxl345.h"
#include "rtc.h"

#define TAG "MAIN"

// Relay control
#define RELAY_PIN           GPIO_NUM_27
#define RELAY_ON_LEVEL      0
#define RELAY_OFF_LEVEL     1

#define TIME_THRESHOLD_SEC  10

// UART1 link from GNSS ESP32
#define LINK_UART           UART_NUM_1
#define LINK_TX_PIN         GPIO_NUM_17
#define LINK_RX_PIN         GPIO_NUM_16
#define LINK_BAUD           115200

static char link_line[64];
static int link_index = 0;

static bool relay_is_on = false;


// --------------------------------------------------
// Relay
// --------------------------------------------------

static void relay_init(void)
{
    gpio_config_t io_conf = {
        .pin_bit_mask = 1ULL << RELAY_PIN,
        .mode = GPIO_MODE_OUTPUT,
        .pull_up_en = GPIO_PULLUP_DISABLE,
        .pull_down_en = GPIO_PULLDOWN_DISABLE,
        .intr_type = GPIO_INTR_DISABLE
    };

    ESP_ERROR_CHECK(gpio_config(&io_conf));

    // Start with UART link connected to receive GNSS
    gpio_set_level(RELAY_PIN, RELAY_ON_LEVEL);
    relay_is_on = true;

    ESP_LOGI(TAG, "Relay initialized - UART link ON");
}

static void relay_off(void)
{
    if (relay_is_on) {
        gpio_set_level(RELAY_PIN, RELAY_OFF_LEVEL);
        relay_is_on = false;

        ESP_LOGW(TAG, "Relay OFF - UART link disconnected");
    }
}

static void relay_on(void)
{
    if (!relay_is_on) {
        gpio_set_level(RELAY_PIN, RELAY_ON_LEVEL);
        relay_is_on = true;

        ESP_LOGI(TAG, "Relay ON - UART link connected");
    }
}


// --------------------------------------------------
// GNSS time processing
// --------------------------------------------------

static void process_link_line(char *line)
{
    char date[16];
    char time_str[16];

    if (sscanf(line, "GNSS,%15[^,],%15s", date, time_str) != 2) {
        return;
    }

    int day, month, year;
    int hour, minute, second;

    // GNSS date: ddmmyy
    if (sscanf(date, "%2d%2d%2d",
               &day, &month, &year) != 3) {
        ESP_LOGW(TAG, "Invalid GNSS date");
        return;
    }

    // GNSS time: hhmmss.ss
    if (sscanf(time_str, "%2d%2d%2d",
               &hour, &minute, &second) != 3) {
        ESP_LOGW(TAG, "Invalid GNSS time");
        return;
    }

    // Basic range validation
    if (day < 1 || day > 31 ||
        month < 1 || month > 12 ||
        hour > 23 || minute > 59 || second > 60) {
        ESP_LOGW(TAG, "GNSS date/time out of range");
        return;
    }

    // Convert 2-digit year to full year
    year = (year >= 80) ? year + 1900 : year + 2000;

    struct tm gnss_time = {0};
    struct tm rtc_time = {0};

    gnss_time.tm_mday = day;
    gnss_time.tm_mon  = month - 1;
    gnss_time.tm_year = year - 1900;
    gnss_time.tm_hour = hour;
    gnss_time.tm_min  = minute;
    gnss_time.tm_sec  = second;

    // Read RTC time
    esp_err_t ret = rtc_get_datetime(&rtc_time);

    if (ret != ESP_OK) {
        ESP_LOGW(TAG, "Could not read RTC: %s",
                 esp_err_to_name(ret));
        return;
    }

    // Both GNSS and RTC must be set to UTC
    time_t gnss_seconds = mktime(&gnss_time);
    time_t rtc_seconds  = mktime(&rtc_time);

    double difference = difftime(gnss_seconds, rtc_seconds);

    if (difference < 0) {
        difference = -difference;
    }

    ESP_LOGI(TAG,
             "GNSS: %02d.%02d.%04d %02d:%02d:%02d",
             day, month, year, hour, minute, second);

    ESP_LOGI(TAG, "RTC difference: %.0f seconds", difference);

    if (difference > TIME_THRESHOLD_SEC) {
        ESP_LOGW(TAG, "TIME MISMATCH!");
        relay_off();
    } else {
        ESP_LOGI(TAG, "Time OK");
        relay_on();
    }
}


// --------------------------------------------------
// UART receive
// --------------------------------------------------

static void uart_link_read(void)
{
    uint8_t rx_data[128];

    int len = uart_read_bytes(
        LINK_UART,
        rx_data,
        sizeof(rx_data),
        0
    );

    for (int i = 0; i < len; i++) {
        char c = (char)rx_data[i];

        if (c == '\n') {
            link_line[link_index] = '\0';

            if (link_index > 0) {
                process_link_line(link_line);
            }

            link_index = 0;
        }
        else if (c != '\r') {
            if (link_index < sizeof(link_line) - 1) {
                link_line[link_index++] = c;
            } else {
                // Buffer overflow - discard current line
                link_index = 0;
            }
        }
    }
}


// --------------------------------------------------
// UART initialization
// --------------------------------------------------

static void uart_link_init(void)
{
    uart_config_t uart_config = {
        .baud_rate = LINK_BAUD,
        .data_bits = UART_DATA_8_BITS,
        .parity = UART_PARITY_DISABLE,
        .stop_bits = UART_STOP_BITS_1,
        .flow_ctrl = UART_HW_FLOWCTRL_DISABLE,
        .source_clk = UART_SCLK_DEFAULT,
    };

    ESP_ERROR_CHECK(uart_driver_install(
        LINK_UART,
        1024,
        0,
        0,
        NULL,
        0
    ));

    ESP_ERROR_CHECK(uart_param_config(
        LINK_UART,
        &uart_config
    ));

    ESP_ERROR_CHECK(uart_set_pin(
        LINK_UART,
        LINK_TX_PIN,
        LINK_RX_PIN,
        UART_PIN_NO_CHANGE,
        UART_PIN_NO_CHANGE
    ));

    ESP_LOGI(TAG, "UART1 link initialized");
}


void app_main(void)
{
    // Use UTC for mktime() comparisons
    setenv("TZ", "UTC0", 1);
    tzset();

    esp_err_t ret = adxl345_init();

    if (ret != ESP_OK) {
        ESP_LOGW(TAG, "ADXL init warning: %s",
                 esp_err_to_name(ret));
    }

    ESP_ERROR_CHECK(ds1307_init());

    rtc_i2c_scan();

    /*
     * Set RTC manually only once if needed.
     * Remove this call after RTC has been set to UTC.
     */
    // ret = rtc_set_time();

    rtc_read_time();

    uart_link_init();
    relay_init();

    int16_t x_raw, y_raw, z_raw;

    while (1) {
        // Receive GNSS time and compare with RTC
        uart_link_read();

        // Read ADXL345 continuously
        ret = adxl345_read_xyz(&x_raw, &y_raw, &z_raw);

        if (ret == ESP_OK) {
            float x_g = x_raw / 256.0f;
            float y_g = y_raw / 256.0f;
            float z_g = z_raw / 256.0f;

            ESP_LOGI(TAG,
                     "X: %.3f g | Y: %.3f g | Z: %.3f g",
                     x_g, y_g, z_g);
        } else {
            ESP_LOGW(TAG, "ADXL345 read failed: %s",
                     esp_err_to_name(ret));
        }

        // Print RTC time
        rtc_read_time();

        vTaskDelay(pdMS_TO_TICKS(1000));
    }
}
