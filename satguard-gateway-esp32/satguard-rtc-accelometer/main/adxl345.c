#include <stdint.h>
#include <stdbool.h>

#include "adxl345.h"

#include "driver/spi_master.h"
#include "driver/gpio.h"
#include "esp_err.h"
#include "esp_log.h"

#define TAG "ADXL345"

// SPI pins
#define SPI_SCLK GPIO_NUM_18
#define SPI_MOSI GPIO_NUM_23
#define SPI_MISO GPIO_NUM_19
#define SPI_CS   GPIO_NUM_2

// ADXL345 registers
#define ADXL345_REG_DEVID       0x00
#define ADXL345_REG_BW_RATE     0x2C
#define ADXL345_REG_POWER_CTL   0x2D
#define ADXL345_REG_DATA_FORMAT 0x31
#define ADXL345_REG_DATAX0      0x32

#define ADXL345_DEVICE_ID       0xE5

static spi_device_handle_t adxl_spi;
static bool spi_initialized = false;
static bool adxl_device_added = false;


// Read one register
static esp_err_t adxl_read_reg(uint8_t reg, uint8_t *value)
{
    if (value == NULL) {
        return ESP_ERR_INVALID_ARG;
    }

    uint8_t tx[2] = {
        (uint8_t)(reg | 0x80),
        0x00
    };

    uint8_t rx[2] = {0};

    spi_transaction_t t = {
        .length = 16,
        .tx_buffer = tx,
        .rx_buffer = rx
    };

    esp_err_t ret = spi_device_transmit(adxl_spi, &t);

    if (ret != ESP_OK) {
        ESP_LOGE(TAG, "Register read failed: %s",
                 esp_err_to_name(ret));
        return ret;
    }

    // ID response is in rx[0] on your current SPI transaction
    *value = rx[0];

    ESP_LOGI(TAG,
             "REG 0x%02X | TX: %02X %02X | RX: %02X %02X | VALUE: %02X",
             reg, tx[0], tx[1], rx[0], rx[1], *value);

    return ESP_OK;
}


// Write one register
static esp_err_t adxl_write_reg(uint8_t reg, uint8_t value)
{
    uint8_t tx[2] = {
        (uint8_t)(reg & 0x3F),
        value
    };

    spi_transaction_t t = {
        .length = 16,
        .tx_buffer = tx
    };

    return spi_device_transmit(adxl_spi, &t);
}


// Initialize ADXL345
esp_err_t adxl345_init(void)
{
    esp_err_t ret;

    // Initialize SPI bus only once
    if (!spi_initialized) {
        spi_bus_config_t buscfg = {
            .mosi_io_num = SPI_MOSI,
            .miso_io_num = SPI_MISO,
            .sclk_io_num = SPI_SCLK,
            .quadwp_io_num = -1,
            .quadhd_io_num = -1,
            .max_transfer_sz = 16
        };

        ret = spi_bus_initialize(
            SPI2_HOST,
            &buscfg,
            SPI_DMA_DISABLED
        );

        if (ret != ESP_OK) {
            ESP_LOGE(TAG, "SPI bus init failed: %s",
                     esp_err_to_name(ret));
            return ret;
        }

        spi_initialized = true;
    }

    // Add SPI device only once
    if (!adxl_device_added) {
        spi_device_interface_config_t devcfg = {
            .clock_speed_hz = 1000000,
            .mode = 3,
            .spics_io_num = SPI_CS,
            .queue_size = 1
        };

        ret = spi_bus_add_device(
            SPI2_HOST,
            &devcfg,
            &adxl_spi
        );

        if (ret != ESP_OK) {
            ESP_LOGE(TAG, "SPI device add failed: %s",
                     esp_err_to_name(ret));
            return ret;
        }

        adxl_device_added = true;
    }

    // Check device ID
    uint8_t devid = 0;

    ret = adxl_read_reg(ADXL345_REG_DEVID, &devid);

    if (ret != ESP_OK) {
        return ret;
    }

    ESP_LOGI(TAG, "Device ID: 0x%02X", devid);

if (devid != ADXL345_DEVICE_ID) {
    ESP_LOGW(TAG, "ADXL345 ID not detected: 0x%02X", devid);
    ESP_LOGW(TAG, "Will continue trying to read sensor");
}

    // Data rate: 100 Hz
    ret = adxl_write_reg(ADXL345_REG_BW_RATE, 0x0A);

    if (ret != ESP_OK) {
        return ret;
    }

    // Full resolution, +/-2g
    ret = adxl_write_reg(ADXL345_REG_DATA_FORMAT, 0x08);

    if (ret != ESP_OK) {
        return ret;
    }

    // Start measurement
    ret = adxl_write_reg(ADXL345_REG_POWER_CTL, 0x08);

    if (ret != ESP_OK) {
        return ret;
    }

    ESP_LOGI(TAG, "ADXL345 initialized");

    return ESP_OK;
}


// Read X, Y, Z
esp_err_t adxl345_read_xyz(int16_t *x,
                           int16_t *y,
                           int16_t *z)
{
    if (x == NULL || y == NULL || z == NULL) {
        return ESP_ERR_INVALID_ARG;
    }

    uint8_t tx[7] = {
        ADXL345_REG_DATAX0 | 0xC0,
        0, 0, 0, 0, 0, 0
    };

    uint8_t rx[7] = {0};

    spi_transaction_t t = {
        .length = sizeof(tx) * 8,
        .tx_buffer = tx,
        .rx_buffer = rx
    };

    esp_err_t ret = spi_device_transmit(adxl_spi, &t);

    if (ret != ESP_OK) {
        ESP_LOGE(TAG, "XYZ SPI read failed: %s",
                 esp_err_to_name(ret));
        return ret;
    }

    ESP_LOGI(TAG,
             "XYZ RX: %02X %02X %02X %02X %02X %02X %02X",
             rx[0], rx[1], rx[2], rx[3],
             rx[4], rx[5], rx[6]);

    // ADXL345 data is little-endian
    *x = (int16_t)(((uint16_t)rx[2] << 8) | rx[1]);
    *y = (int16_t)(((uint16_t)rx[4] << 8) | rx[3]);
    *z = (int16_t)(((uint16_t)rx[6] << 8) | rx[5]);

    return ESP_OK;
}