#ifndef ADXL345_H
#define ADXL345_H

#include <stdint.h>
#include "esp_err.h"

esp_err_t adxl345_init(void);

esp_err_t adxl345_read_xyz(int16_t *x,
                           int16_t *y,
                           int16_t *z);

#endif