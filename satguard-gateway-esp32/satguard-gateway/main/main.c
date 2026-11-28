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
 * - process_nmea_line(): Parses NMEA RMC and GGA sentences, extracts
 *   navigation data, and transmits GNSS date and time to the Main ESP32.
 * - app_main(): Initializes system peripherals and continuously receives
 *   and processes NMEA data from the GNSS receiver.
 *
 * Communication:
 * - GNSS Receiver: UART2, 115200 baud.
 * - Main ESP32: UART1, 115200 baud.
 *
 * Data transmitted to the Main ESP32:
 * GNSS,ddmmyy,hhmmss
 *
 * The Main ESP32 is responsible for RTC synchronization, time comparison,
 * and relay control.
 */





#include <stdio.h>
#include "driver/gpio.h"
#include "esp_err.h"
#include "nvs_flash.h"
#include "driver/uart.h"
#include "esp_log.h"
#include "hal/efuse_hal.h"
#include "esp_system.h"
#include <string.h>
#include <stdlib.h>
#include <stdbool.h>


// Defines
#define TAG "ESP"
#define UART_TX 17
#define UART_RX 16
#define NMEA_BUFFER_SIZE 128


#define LINK_UART       UART_NUM_1
#define LINK_TX_PIN     GPIO_NUM_25
#define LINK_RX_PIN     GPIO_NUM_26
#define LINK_BAUD       115200


// Variables
uint8_t data[128];
char nmea_line [NMEA_BUFFER_SIZE];
int nmea_index = 0;
double latitude = 0.0;
double longitude = 0.0;
uint8_t satellites = 0;
double hdop = 0.0;
char utc_time[9] = "00:00:00";
uint8_t unit_8t = 0;  // 0 = stopped, 1 = moving

// NVS initialization
void nvs_init(){
    esp_err_t err = nvs_flash_init();

    if(err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NOT_ENOUGH_SPACE){
            ESP_LOGI(TAG,"Erasing NVS..");
        err = nvs_flash_erase();
            ESP_LOGI(TAG,"NVS Erased..Initializing..");
        err = nvs_flash_init();
            ESP_LOGI(TAG,"NVS initialized..");
    }else{
            ESP_LOGI(TAG,"NVS has been initialized");
    }
}

// Link UART initialization
void init_link_uart(void)
{
    uart_config_t uart_config = {
        .baud_rate = LINK_BAUD,
        .data_bits = UART_DATA_8_BITS,
        .parity = UART_PARITY_DISABLE,
        .stop_bits = UART_STOP_BITS_1,
        .flow_ctrl = UART_HW_FLOWCTRL_DISABLE,
        .source_clk = UART_SCLK_DEFAULT
    };

    ESP_ERROR_CHECK(uart_driver_install(
        LINK_UART, 1024, 0, 0, NULL, 0
    ));

    ESP_ERROR_CHECK(uart_param_config(
        LINK_UART, &uart_config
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

// GNSS UART initialization
void init_uart(){

    uart_config_t uart_config = {
        .baud_rate = 115200,
        .data_bits = UART_DATA_8_BITS,
        .parity = UART_PARITY_DISABLE,
        .stop_bits = UART_STOP_BITS_1,
        .flow_ctrl = UART_HW_FLOWCTRL_DISABLE,
        .rx_flow_ctrl_thresh = 122
    };

    ESP_ERROR_CHECK(uart_param_config(UART_NUM_2, &uart_config));


    // Set UART pins

    ESP_ERROR_CHECK(uart_set_pin(UART_NUM_2,UART_TX,UART_RX,UART_PIN_NO_CHANGE,UART_PIN_NO_CHANGE));

    // Install UART driver

    const int uart_buff = (1024 * 2);
    QueueHandle_t uart_queue;

    ESP_ERROR_CHECK(uart_driver_install(UART_NUM_2,uart_buff,uart_buff,10,&uart_queue,0));

    ESP_LOGI(TAG, "UART has been initialized");

}


double nmea_to_degrees(char *value, char hemisphere)
{
    double raw = atof(value);

    int degrees = (int)(raw / 100);
    double minutes = raw - (degrees * 100);

    double result = degrees + minutes / 60.0;

    if (hemisphere == 'S' || hemisphere == 'W')
        result = -result;

    return result;
}


void process_nmea_line(char *line)
{
    if (line == NULL || line[0] != '$')
        return;

    char *fields[16];
    int field_count = 0;

    // Split fields while preserving empty fields
    fields[field_count++] = line;

    for (char *p = line; *p != '\0' && field_count < 16; p++)
    {
        if (*p == ',')
        {
            *p = '\0';
            fields[field_count++] = p + 1;
        }
    }

    // RMC - UTC time, date, coordinates, and movement
    if (strstr(fields[0], "RMC") != NULL && field_count >= 10)
    {
        // A = valid, V = invalid
        if (fields[2][0] == 'A')
        {
            // Check whether time and date are valid
            if (strlen(fields[1]) >= 6 &&
                strlen(fields[9]) >= 6)
            {
                // UTC time: hhmmss.ss -> hh:mm:ss
                snprintf(utc_time, sizeof(utc_time),
                         "%.2s:%.2s:%.2s",
                         fields[1],
                         fields[1] + 2,
                         fields[1] + 4);

                // Send date and time to the RTC ESP32
                char tx_msg[32];

                snprintf(tx_msg, sizeof(tx_msg),
                         "GNSS,%.6s,%.6s\n",
                         fields[9],
                         fields[1]);

                uart_write_bytes(
                    LINK_UART,
                    tx_msg,
                    strlen(tx_msg)
                );
            }

            // Coordinates
            latitude = nmea_to_degrees(fields[3], fields[4][0]);
            longitude = nmea_to_degrees(fields[5], fields[6][0]);

            // Speed in knots
            double speed_knots = atof(fields[7]);

            // 0 = stopped, 1 = moving
            unit_8t = (speed_knots > 0.5) ? 1 : 0;

            ESP_LOGI(TAG,
                     "LAT: %.6f | LON: %.6f | UTC: %s | MOVING: %u",
                     latitude,
                     longitude,
                     utc_time,
                     unit_8t);
        }
    }

    // GGA - satellites and HDOP
    else if (strstr(fields[0], "GGA") != NULL && field_count >= 9)
    {
        satellites = (uint8_t)atoi(fields[7]);
        hdop = atof(fields[8]);

        ESP_LOGI(TAG,
                 "SAT: %u | HDOP: %.2f",
                 satellites,
                 hdop);
    }
}

void app_main(void)
{

    nvs_init();
    init_uart();
    init_link_uart();

    bool collecting_nmea = false;

    while (1)
    {
        int length = uart_read_bytes(
        UART_NUM_2,
        data,
        sizeof(data),
        pdMS_TO_TICKS(200)
        );

    if (length > 0)
    {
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
                        nmea_index = 0;
                        collecting_nmea = false;
                    }
                }
            }
        }
    }
}
}