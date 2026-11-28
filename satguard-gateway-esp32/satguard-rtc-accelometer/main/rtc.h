#ifndef RTC_H
#define RTC_H

#include "esp_err.h"
#include <time.h>

esp_err_t ds1307_init(void);
esp_err_t rtc_set_time(void);
esp_err_t rtc_read_time(void);
esp_err_t rtc_get_datetime(struct tm *out);
void rtc_i2c_scan(void);

#endif