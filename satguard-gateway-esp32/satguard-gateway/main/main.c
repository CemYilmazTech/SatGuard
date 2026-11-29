/*
 * Project: GNSS-Based RTC Synchronization and Anti-Spoofing System
 *
 * Description:
 * This firmware runs on the GNSS ESP32 board. It receives navigation
 * data from a GNSS receiver, processes NMEA sentences, and transmits
 * valid GNSS date and UTC time to the Main ESP32 for RTC comparison.
 *
 * Main Functions:
 * - nvs_init(): Initializes the Non-Volatile Storage (NVS).
 * - init_uart(): Configures UART2 for communication with the GNSS receiver.
 * - init_link_uart(): Configures UART1 for communication with the Main ESP32.
 * - nmea_to_degrees(): Converts NMEA coordinates to decimal degrees.
 * - calculate_hmac(): Generates an HMAC-SHA256 authentication code.
 * - process_nmea_line(): Parses NMEA RMC and GGA sentences, extracts
 *   navigation data, and transmits authenticated GNSS date and UTC time.
 * - app_main(): Initializes system peripherals and continuously receives
 *   and processes NMEA data from the GNSS receiver.
 *
 * Communication:
 * - GNSS Receiver: UART2, 115200 baud.
 * - Main ESP32: UART1, 115200 baud.
 *
 * Data transmitted to the Main ESP32:
 * GNSS,ddmmyy,hhmmss,HMAC
 *
 * Cryptographic Protection:
 * - HMAC-SHA256 is used to authenticate the transmitted GNSS data.
 * - The GNSS ESP32 generates an HMAC using a shared secret key.
 * - The Main ESP32 can calculate its own HMAC using the same key
 *   and compare it with the received authentication code.
 * - This helps detect modified or forged UART messages.
 *
 * Note:
 * HMAC provides message authentication and integrity, not encryption.
 * The transmitted data remains readable. HMAC does not authenticate
 * the GNSS satellite signal itself.
 *
 * The Main ESP32 is responsible for RTC synchronization,
 * time comparison, HMAC verification, and relay control.
 */

#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <stdlib.h>
#include <stdbool.h>

#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

#include "driver/gpio.h"
#include "driver/uart.h"

#include "esp_err.h"
#include "esp_log.h"
#include "nvs_flash.h"

#include "mbedtls/md.h"


// ================= DEFINES =================

#define TAG                 "ESP"

#define UART_TX             GPIO_NUM_17
#define UART_RX             GPIO_NUM_16

#define NMEA_BUFFER_SIZE    128
#define UART_BUFFER_SIZE    2048

#define LINK_UART           UART_NUM_1
#define LINK_TX_PIN         GPIO_NUM_25
#define LINK_RX_PIN         GPIO_NUM_26
#define LINK_BAUD           115200

#define GNSS_UART           UART_NUM_2
#define GNSS_BAUD           115200

// DEMO KEY ONLY.
// Replace with a securely provisioned secret key for real deployment.
#define HMAC_KEY            "SATGUARD_DEMO_KEY_123456789012"


// ================= VARIABLES =================

static uint8_t data[128];

static char nmea_line[NMEA_BUFFER_SIZE];
static int nmea_index = 0;

static double latitude = 0.0;
static double longitude = 0.0;

static uint8_t satellites = 0;
static double hdop = 0.0;

static char utc_time[9] = "00:00:00";

static uint8_t unit_8t = 0;  // 0 = stopped, 1 = moving


// ================= NVS INITIALIZATION =================

static void nvs_init(void)
{
    esp_err_t err = nvs_flash_init();

    if (err == ESP_ERR_NVS_NO_FREE_PAGES ||
        err == ESP_ERR_NVS_NOT_ENOUGH_SPACE)
    {
        ESP_LOGW(TAG, "Erasing NVS...");

        ESP_ERROR_CHECK(nvs_flash_erase());

        err = nvs_flash_init();
    }

    ESP_ERROR_CHECK(err);

    ESP_LOGI(TAG, "NVS initialized");
}


// ================= LINK UART INITIALIZATION =================

static void init_link_uart(void)
{
    uart_config_t uart_config = {
            .baud_rate = LINK_BAUD,
            .data_bits = UART_DATA_8_BITS,
            .parity = UART_PARITY_DISABLE,
            .stop_bits = UART_STOP_BITS_1,
            .flow_ctrl = UART_HW_FLOWCTRL_DISABLE,
            .source_clk = UART_SCLK_DEFAULT
    };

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

    ESP_ERROR_CHECK(uart_driver_install(
            LINK_UART,
            UART_BUFFER_SIZE,
            0,
            0,
            NULL,
            0
    ));

    ESP_LOGI(TAG, "UART1 link initialized");
}


// ================= GNSS UART INITIALIZATION =================

static void init_uart(void)
{
    uart_config_t uart_config = {
            .baud_rate = GNSS_BAUD,
            .data_bits = UART_DATA_8_BITS,
            .parity = UART_PARITY_DISABLE,
            .stop_bits = UART_STOP_BITS_1,
            .flow_ctrl = UART_HW_FLOWCTRL_DISABLE,
            .source_clk = UART_SCLK_DEFAULT
    };

    ESP_ERROR_CHECK(uart_param_config(
            GNSS_UART,
            &uart_config
    ));

    ESP_ERROR_CHECK(uart_set_pin(
            GNSS_UART,
            UART_TX,
            UART_RX,
            UART_PIN_NO_CHANGE,
            UART_PIN_NO_CHANGE
    ));

    ESP_ERROR_CHECK(uart_driver_install(
            GNSS_UART,
            UART_BUFFER_SIZE,
            0,
            0,
            NULL,
            0
    ));

    ESP_LOGI(TAG, "GNSS UART2 initialized");
}


// ================= NMEA COORDINATES =================

static bool nmea_to_degrees(
        const char *value,
        char hemisphere,
        double *result)
{
    if (value == NULL ||
        result == NULL ||
        value[0] == '\0')
    {
        return false;
    }

    double raw = atof(value);

    if (raw <= 0.0)
    {
        return false;
    }

    int degrees = (int)(raw / 100.0);

    double minutes = raw - (degrees * 100.0);

    if (minutes < 0.0 || minutes >= 60.0)
    {
        return false;
    }

    double decimal_degrees =
            degrees + minutes / 60.0;

    if (hemisphere == 'S' || hemisphere == 'W')
    {
        decimal_degrees = -decimal_degrees;
    }
    else if (hemisphere != 'N' && hemisphere != 'E')
    {
        return false;
    }

    *result = decimal_degrees;

    return true;
}


// ================= HMAC-SHA256 =================

static esp_err_t calculate_hmac(
        const char *message,
        char *output)
{
    if (message == NULL || output == NULL)
    {
        return ESP_ERR_INVALID_ARG;
    }

    unsigned char hmac[32];

    const mbedtls_md_info_t *md_info =
            mbedtls_md_info_from_type(MBEDTLS_MD_SHA256);

    if (md_info == NULL)
    {
        ESP_LOGE(TAG, "SHA256 not available");

        return ESP_FAIL;
    }

    int ret = mbedtls_md_hmac(
            md_info,
            (const unsigned char *)HMAC_KEY,
            strlen(HMAC_KEY),
            (const unsigned char *)message,
            strlen(message),
            hmac
    );

    if (ret != 0)
    {
        ESP_LOGE(TAG, "HMAC calculation failed");

        return ESP_FAIL;
    }

    // Convert 32-byte HMAC to 64 hexadecimal characters
    for (int i = 0; i < 32; i++)
    {
        sprintf(&output[i * 2], "%02x", hmac[i]);
    }

    output[64] = '\0';

    return ESP_OK;
}


// ================= NMEA PARSER =================

static void process_nmea_line(char *line)
{
    if (line == NULL || line[0] != '$')
    {
        return;
    }

    char *fields[16];

    int field_count = 0;

    // Split NMEA fields while preserving empty fields
    fields[field_count++] = line;

    for (char *p = line; *p != '\0'; p++)
    {
        if (*p == ',')
        {
            *p = '\0';

            if (field_count < 16)
            {
                fields[field_count++] = p + 1;
            }
            else
            {
                break;
            }
        }
    }


    // ================= RMC =================

    if (strstr(fields[0], "RMC") != NULL &&
        field_count >= 10)
    {
        // A = valid, V = invalid
        if (fields[2][0] != 'A')
        {
            ESP_LOGW(TAG, "RMC invalid");

            return;
        }

        // Check UTC time and date
        if (strlen(fields[1]) < 6 ||
            strlen(fields[9]) < 6)
        {
            ESP_LOGW(TAG, "Invalid RMC time/date");

            return;
        }

        // Check coordinate fields
        if (fields[3][0] == '\0' ||
            fields[4][0] == '\0' ||
            fields[5][0] == '\0' ||
            fields[6][0] == '\0')
        {
            ESP_LOGW(TAG, "Invalid RMC coordinates");

            return;
        }

        // Convert coordinates
        double new_latitude;
        double new_longitude;

        bool lat_valid = nmea_to_degrees(
                fields[3],
                fields[4][0],
                &new_latitude
        );

        bool lon_valid = nmea_to_degrees(
                fields[5],
                fields[6][0],
                &new_longitude
        );

        if (!lat_valid || !lon_valid)
        {
            ESP_LOGW(TAG, "Coordinate conversion failed");

            return;
        }

        latitude = new_latitude;
        longitude = new_longitude;


        // UTC time: hhmmss.ss -> hh:mm:ss
        snprintf(
                utc_time,
                sizeof(utc_time),
                "%.2s:%.2s:%.2s",
                fields[1],
                fields[1] + 2,
                fields[1] + 4
        );


        // Speed in knots
        double speed_knots = atof(fields[7]);

        // 0 = stopped, 1 = moving
        unit_8t = (speed_knots > 0.5) ? 1 : 0;


        // ================= HMAC TRANSMISSION =================

        // Original payload:
        // GNSS,ddmmyy,hhmmss

        char payload[32];

        snprintf(
                payload,
                sizeof(payload),
                "GNSS,%.6s,%.6s",
                fields[9],
                fields[1]
        );

        // Calculate HMAC-SHA256
        char hmac_hex[65];

        if (calculate_hmac(payload, hmac_hex) == ESP_OK)
        {
            // Final message:
            // GNSS,ddmmyy,hhmmss,HMAC

            char tx_msg[110];

            snprintf(
                    tx_msg,
                    sizeof(tx_msg),
                    "%s,%s\n",
                    payload,
                    hmac_hex
            );

            // Send authenticated GNSS data to Main ESP32
            int written = uart_write_bytes(
                    LINK_UART,
                    tx_msg,
                    strlen(tx_msg)
            );

            if (written < 0)
            {
                ESP_LOGE(TAG, "UART1 transmission failed");
            }
            else
            {
                ESP_LOGI(TAG, "GNSS data with HMAC transmitted");
            }
        }
        else
        {
            ESP_LOGE(TAG, "HMAC calculation failed");
        }


        ESP_LOGI(
                TAG,
                "LAT: %.6f | LON: %.6f | UTC: %s | MOVING: %u",
                latitude,
                longitude,
                utc_time,
                unit_8t
        );
    }


        // ================= GGA =================

    else if (strstr(fields[0], "GGA") != NULL &&
             field_count >= 9)
    {
        // GGA fix quality:
        // 0 = invalid
        // 1 = GPS fix
        // 2 = DGPS fix

        int fix_quality = atoi(fields[6]);

        if (fix_quality == 0)
        {
            satellites = 0;
            hdop = 99.99;

            ESP_LOGW(TAG, "GGA: No GNSS fix");

            return;
        }

        satellites = (uint8_t)atoi(fields[7]);

        hdop = atof(fields[8]);

        ESP_LOGI(
                TAG,
                "SAT: %u | HDOP: %.2f | FIX: %d",
                satellites,
                hdop,
                fix_quality
        );
    }
}


// ================= APP MAIN =================

void app_main(void)
{
    nvs_init();

    init_uart();

    init_link_uart();

    bool collecting_nmea = false;

    while (1)
    {
        int length = uart_read_bytes(
                GNSS_UART,
                data,
                sizeof(data),
                pdMS_TO_TICKS(200)
        );

        if (length <= 0)
        {
            continue;
        }

        for (int i = 0; i < length; i++)
        {
            char c = (char)data[i];

            // Start a new NMEA sentence
            if (c == '$')
            {
                nmea_index = 0;

                nmea_line[nmea_index++] = c;

                collecting_nmea = true;
            }
            else if (collecting_nmea)
            {
                if (c == '\n')
                {
                    nmea_line[nmea_index] = '\0';

                    if (nmea_index > 0)
                    {
                        process_nmea_line(nmea_line);
                    }

                    nmea_index = 0;

                    collecting_nmea = false;
                }
                else if (c != '\r')
                {
                    if (nmea_index < NMEA_BUFFER_SIZE - 1)
                    {
                        nmea_line[nmea_index++] = c;
                    }
                    else
                    {
                        // Buffer overflow: discard current sentence
                        nmea_index = 0;

                        collecting_nmea = false;

                        ESP_LOGW(TAG, "NMEA sentence too long");
                    }
                }
            }
        }
    }
}