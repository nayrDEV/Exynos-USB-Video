#define _POSIX_C_SOURCE 200809L

#include "receiver.h"

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

/*
 * Standard 13-byte USB HID Gamepad Report Descriptor tailored for Android Generic.kl:
 *   Bytes 0..1  : 16 buttons (A, B, C, X, Y, Z, L1, R1, L2, R2, Select, Start, Mode, L3, R3, Extra)
 *   Byte  2     : 4-bit Hat Switch (0..7 = N..NW, 8 = centered/null) + 4-bit padding
 *   Bytes 3..10 : 4x int16 axes (X, Y, Z, Rz) in [-32768..32767]
 *   Bytes 11..12: 2x uint8 Simulation triggers (Brake = LTrigger, Accelerator = RTrigger) in [0..255]
 */
static const uint8_t kGamepadHidReportDesc[] = {
    0x05, 0x01,             /* Usage Page (Generic Desktop Ctrls) */
    0x09, 0x05,             /* Usage (Game Pad) */
    0xA1, 0x01,             /* Collection (Application) */
    0xA1, 0x00,             /*   Collection (Physical) */

    /* 16 Buttons -> 2 bytes */
    0x05, 0x09,             /*     Usage Page (Button) */
    0x19, 0x01,             /*     Usage Minimum (Button 1) */
    0x29, 0x10,             /*     Usage Maximum (Button 16) */
    0x15, 0x00,             /*     Logical Minimum (0) */
    0x25, 0x01,             /*     Logical Maximum (1) */
    0x75, 0x01,             /*     Report Size (1) */
    0x95, 0x10,             /*     Report Count (16) */
    0x81, 0x02,             /*     Input (Data,Var,Abs) */

    /* D-Pad Hat Switch (4 bits) + 4 bits padding -> 1 byte */
    0x05, 0x01,             /*     Usage Page (Generic Desktop Ctrls) */
    0x09, 0x39,             /*     Usage (Hat switch) */
    0x15, 0x00,             /*     Logical Minimum (0) */
    0x25, 0x07,             /*     Logical Maximum (7) */
    0x35, 0x00,             /*     Physical Minimum (0) */
    0x46, 0x3B, 0x01,       /*     Physical Maximum (315) */
    0x65, 0x14,             /*     Unit (Eng Rot: Angular Pos) */
    0x75, 0x04,             /*     Report Size (4) */
    0x95, 0x01,             /*     Report Count (1) */
    0x81, 0x42,             /*     Input (Data,Var,Abs,Null) */
    0x65, 0x00,             /*     Unit (None) */
    0x75, 0x04,             /*     Report Size (4) */
    0x95, 0x01,             /*     Report Count (1) */
    0x81, 0x03,             /*     Input (Const,Var,Abs) */

    /* Dual Analog Sticks: X, Y, Z, Rz (4x int16) -> 8 bytes */
    0x05, 0x01,             /*     Usage Page (Generic Desktop Ctrls) */
    0x09, 0x30,             /*     Usage (X) */
    0x09, 0x31,             /*     Usage (Y) */
    0x09, 0x32,             /*     Usage (Z) */
    0x09, 0x35,             /*     Usage (Rz) */
    0x16, 0x00, 0x80,       /*     Logical Minimum (-32768) */
    0x26, 0xFF, 0x7F,       /*     Logical Maximum (32767) */
    0x75, 0x10,             /*     Report Size (16) */
    0x95, 0x04,             /*     Report Count (4) */
    0x81, 0x02,             /*     Input (Data,Var,Abs) */

    /* Analog Triggers: Brake (LT) & Accelerator (RT) (2x uint8) -> 2 bytes */
    0x05, 0x02,             /*     Usage Page (Simulation Controls) */
    0x09, 0xC5,             /*     Usage (Brake) */
    0x09, 0xC4,             /*     Usage (Accelerator) */
    0x15, 0x00,             /*     Logical Minimum (0) */
    0x26, 0xFF, 0x00,       /*     Logical Maximum (255) */
    0x75, 0x08,             /*     Report Size (8) */
    0x95, 0x02,             /*     Report Count (2) */
    0x81, 0x02,             /*     Input (Data,Var,Abs) */

    0xC0,                   /*   End Collection */
    0xC0                    /* End Collection */
};

static void sleep_ms(unsigned int ms) {
    struct timespec ts;
    ts.tv_sec = ms / 1000u;
    ts.tv_nsec = (long)(ms % 1000u) * 1000000L;
    nanosleep(&ts, NULL);
}

static int aoa_send_string(libusb_device_handle *handle, uint16_t index, const char *str) {
    size_t len = strlen(str) + 1; /* Include NUL terminator per AOA spec */
    return libusb_control_transfer(
        handle,
        LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
        AOA_REQ_SEND_STRING,
        0,
        index,
        (unsigned char *)str,
        (uint16_t)len,
        1500
    );
}

static bool is_aoa_pid(uint16_t pid) {
    return pid == EXD_USB_PID_AOA || pid == EXD_USB_PID_AOA_ADB;
}

static int claim_aoa_device(libusb_context *ctx,
                            libusb_device *usb_dev,
                            const struct libusb_device_descriptor *desc,
                            bool verbose,
                            exd_aoa_device_t *out) {
    libusb_device_handle *handle = NULL;
    int rc = libusb_open(usb_dev, &handle);
    if (rc != 0) {
        fprintf(stderr, "[AOA] libusb_open(0x%04x:0x%04x) failed: %s (check udev rules)\n",
                desc->idVendor, desc->idProduct, libusb_error_name(rc));
        return rc;
    }

    struct libusb_config_descriptor *cfg = NULL;
    rc = libusb_get_active_config_descriptor(usb_dev, &cfg);
    if (rc != 0) {
        fprintf(stderr, "[AOA] Failed to get active USB config descriptor: %s\n",
                libusb_error_name(rc));
        libusb_close(handle);
        return rc;
    }

    int found_iface = -1;
    uint8_t ep_in = 0, ep_out = 0;
    uint16_t max_in = 512, max_out = 512;

    /* Interface 0 on AOA (2D00/2D01) is the vendor-specific AOA bulk interface */
    for (uint8_t i = 0; i < cfg->bNumInterfaces; i++) {
        const struct libusb_interface *iface = &cfg->interface[i];
        if (iface->num_altsetting <= 0) {
            continue;
        }
        const struct libusb_interface_descriptor *alt = &iface->altsetting[0];
        /* AOA bulk interface is Class 0xFF, SubClass 0xFF (ADB is Class 0xFF, SubClass 0x42) */
        if (alt->bInterfaceClass != LIBUSB_CLASS_VENDOR_SPEC || alt->bInterfaceSubClass != 0xFF) {
            continue;
        }
        uint8_t cand_in = 0, cand_out = 0;
        uint16_t cand_max_in = 512, cand_max_out = 512;
        for (uint8_t e = 0; e < alt->bNumEndpoints; e++) {
            const struct libusb_endpoint_descriptor *ep = &alt->endpoint[e];
            if ((ep->bmAttributes & LIBUSB_TRANSFER_TYPE_MASK) != LIBUSB_TRANSFER_TYPE_BULK) {
                continue;
            }
            if ((ep->bEndpointAddress & LIBUSB_ENDPOINT_DIR_MASK) == LIBUSB_ENDPOINT_IN) {
                if (cand_in == 0) {
                    cand_in = ep->bEndpointAddress;
                    cand_max_in = ep->wMaxPacketSize;
                }
            } else {
                if (cand_out == 0) {
                    cand_out = ep->bEndpointAddress;
                    cand_max_out = ep->wMaxPacketSize;
                }
            }
        }
        if (cand_in != 0 && cand_out != 0) {
            found_iface = alt->bInterfaceNumber;
            ep_in = cand_in;
            ep_out = cand_out;
            max_in = cand_max_in;
            max_out = cand_max_out;
            break;
        }
    }

    libusb_free_config_descriptor(cfg);

    if (found_iface < 0) {
        fprintf(stderr, "[AOA] No AOA Bulk IN/OUT interface found on 0x%04x:0x%04x\n",
                desc->idVendor, desc->idProduct);
        libusb_close(handle);
        return LIBUSB_ERROR_NOT_FOUND;
    }

    bool detached = false;
    if (libusb_kernel_driver_active(handle, found_iface) == 1) {
        if (libusb_detach_kernel_driver(handle, found_iface) == 0) {
            detached = true;
        }
    }

    rc = libusb_claim_interface(handle, found_iface);
    if (rc != 0) {
        fprintf(stderr, "[AOA] libusb_claim_interface(%d) failed: %s\n",
                found_iface, libusb_error_name(rc));
        if (detached) {
            libusb_attach_kernel_driver(handle, found_iface);
        }
        libusb_close(handle);
        return rc;
    }

    /* Clear any stale halt/toggle state on endpoints */
    libusb_clear_halt(handle, ep_in);
    libusb_clear_halt(handle, ep_out);

    memset(out, 0, sizeof(*out));
    out->usb_ctx = ctx;
    out->dev_handle = handle;
    out->interface_num = found_iface;
    out->ep_in = ep_in;
    out->ep_out = ep_out;
    out->max_packet_in = max_in;
    out->max_packet_out = max_out;
    out->vid = desc->idVendor;
    out->pid = desc->idProduct;
    out->kernel_driver_detached = detached;

    if (verbose) {
        fprintf(stderr,
                "[AOA] Claimed accessory 0x%04x:0x%04x iface=%d EP_IN=0x%02x(%uB) EP_OUT=0x%02x(%uB)\n",
                out->vid, out->pid, out->interface_num,
                out->ep_in, out->max_packet_in,
                out->ep_out, out->max_packet_out);
    }
    return 0;
}

static int find_and_claim_existing_aoa(libusb_context *ctx, bool verbose, exd_aoa_device_t *out) {
    libusb_device **list = NULL;
    ssize_t cnt = libusb_get_device_list(ctx, &list);
    if (cnt < 0) {
        return (int)cnt;
    }

    int rc = LIBUSB_ERROR_NO_DEVICE;
    for (ssize_t i = 0; i < cnt; i++) {
        struct libusb_device_descriptor desc;
        if (libusb_get_device_descriptor(list[i], &desc) != 0) {
            continue;
        }
        if (desc.idVendor == EXD_USB_VID_GOOGLE && is_aoa_pid(desc.idProduct)) {
            rc = claim_aoa_device(ctx, list[i], &desc, verbose, out);
            if (rc == 0) {
                break;
            }
        }
    }

    libusb_free_device_list(list, 1);
    return rc;
}

static int switch_samsung_to_aoa(libusb_context *ctx,
                                 const char *description,
                                 bool verbose) {
    libusb_device **list = NULL;
    ssize_t cnt = libusb_get_device_list(ctx, &list);
    if (cnt < 0) {
        return (int)cnt;
    }

    int switched = LIBUSB_ERROR_NO_DEVICE;
    for (ssize_t i = 0; i < cnt; i++) {
        struct libusb_device_descriptor desc;
        if (libusb_get_device_descriptor(list[i], &desc) != 0) {
            continue;
        }
        if (desc.idVendor != EXD_USB_VID_SAMSUNG) {
            continue;
        }

        libusb_device_handle *handle = NULL;
        int rc = libusb_open(list[i], &handle);
        if (rc != 0) {
            fprintf(stderr,
                    "[AOA] Found Samsung USB 0x%04x:0x%04x but failed to open: %s\n"
                    "      Install linux-receiver/udev/99-exynos-custom-dex.rules and replug!\n",
                    desc.idVendor, desc.idProduct, libusb_error_name(rc));
            switched = rc;
            continue;
        }

        uint8_t proto_buf[2] = {0, 0};
        rc = libusb_control_transfer(
            handle,
            LIBUSB_ENDPOINT_IN | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
            AOA_REQ_GET_PROTOCOL,
            0, 0,
            proto_buf, sizeof(proto_buf),
            1500
        );
        if (rc < 2) {
            if (verbose) {
                fprintf(stderr, "[AOA] Device 0x%04x:0x%04x rejected AOA_GET_PROTOCOL (%s)\n",
                        desc.idVendor, desc.idProduct,
                        rc < 0 ? libusb_error_name(rc) : "short read");
            }
            libusb_close(handle);
            continue;
        }

        uint16_t aoa_version = (uint16_t)proto_buf[0] | ((uint16_t)proto_buf[1] << 8);
        fprintf(stderr, "[AOA] Samsung device 0x%04x:0x%04x supports AOA v%u; negotiating (%s)...\n",
                desc.idVendor, desc.idProduct, aoa_version,
                description ? description : AOA_STR_DESC_MIRROR);

        if (aoa_version < 2) {
            fprintf(stderr, "[AOA] Warning: AOA version %u < 2 (AOA HID gamepad unavailable)\n",
                    aoa_version);
        }

        const char *desc_str = (description && description[0]) ? description : AOA_STR_DESC_MIRROR;
        rc = aoa_send_string(handle, AOA_STR_IDX_MANUFACTURER, AOA_STR_MANUFACTURER);
        if (rc >= 0) rc = aoa_send_string(handle, AOA_STR_IDX_MODEL, AOA_STR_MODEL);
        if (rc >= 0) rc = aoa_send_string(handle, AOA_STR_IDX_DESCRIPTION, desc_str);
        if (rc >= 0) rc = aoa_send_string(handle, AOA_STR_IDX_VERSION, AOA_STR_VERSION);
        if (rc >= 0) rc = aoa_send_string(handle, AOA_STR_IDX_URI, AOA_STR_URI);
        if (rc >= 0) rc = aoa_send_string(handle, AOA_STR_IDX_SERIAL, AOA_STR_SERIAL);

        if (rc < 0) {
            fprintf(stderr, "[AOA] Failed sending AOA identity strings: %s\n",
                    libusb_error_name(rc));
            libusb_close(handle);
            switched = rc;
            continue;
        }

        rc = libusb_control_transfer(
            handle,
            LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
            AOA_REQ_START_ACCESSORY,
            0, 0,
            NULL, 0,
            1500
        );
        libusb_close(handle);

        if (rc < 0) {
            fprintf(stderr, "[AOA] AOA_START_ACCESSORY failed: %s\n", libusb_error_name(rc));
            switched = rc;
            continue;
        }

        switched = 0;
        break;
    }

    libusb_free_device_list(list, 1);
    return switched;
}

int aoa_open_or_switch(libusb_context *ctx,
                       const char *description,
                       bool verbose,
                       exd_aoa_device_t *out_dev) {
    /* 1. Fast path: phone is already enumerated in AOA mode (18d1:2d00 or 2d01) */
    int rc = find_and_claim_existing_aoa(ctx, verbose, out_dev);
    if (rc == 0) {
        return 0;
    }

    /* 2. Switch any attached Samsung phone (04e8:*) into AOA 2.0 mode */
    rc = switch_samsung_to_aoa(ctx, description, verbose);
    if (rc != 0) {
        return rc;
    }

    /* 3. Wait up to 6 seconds for USB bus re-enumeration into 18d1:2d00/2d01 */
    for (int attempt = 0; attempt < 60; attempt++) {
        sleep_ms(100);
        rc = find_and_claim_existing_aoa(ctx, verbose, out_dev);
        if (rc == 0) {
            /* Give Android's UsbAttachActivity / MirrorForegroundService a brief moment */
            sleep_ms(150);
            return 0;
        }
    }

    fprintf(stderr, "[AOA] Timed out waiting for Samsung phone to re-enumerate in AOA mode.\n");
    return LIBUSB_ERROR_TIMEOUT;
}

void aoa_close(exd_aoa_device_t *dev) {
    if (!dev || !dev->dev_handle) {
        return;
    }

    if (dev->gamepad_hid_registered) {
        aoa_hid_unregister_gamepad(dev);
    }

    libusb_release_interface(dev->dev_handle, dev->interface_num);
    if (dev->kernel_driver_detached) {
        libusb_attach_kernel_driver(dev->dev_handle, dev->interface_num);
    }
    libusb_close(dev->dev_handle);
    dev->dev_handle = NULL;
}

/* ============================================================================
 * AOA 2.0 Native Kernel HID (Gamepad)
 * ============================================================================ */
int aoa_hid_register_gamepad(exd_aoa_device_t *dev, uint16_t hid_id) {
    if (!dev || !dev->dev_handle) {
        return LIBUSB_ERROR_INVALID_PARAM;
    }
    if (dev->gamepad_hid_registered && dev->gamepad_hid_id == hid_id) {
        return 0;
    }

    const uint16_t desc_len = (uint16_t)sizeof(kGamepadHidReportDesc);

    /* Ensure clean slot in case previous session crashed without unregistering */
    libusb_control_transfer(
        dev->dev_handle,
        LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
        AOA_REQ_UNREGISTER_HID,
        hid_id, 0, NULL, 0, 500
    );

    int rc = libusb_control_transfer(
        dev->dev_handle,
        LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
        AOA_REQ_REGISTER_HID,
        hid_id,
        desc_len,
        NULL, 0,
        1000
    );
    if (rc < 0) {
        fprintf(stderr, "[AOA-HID] REGISTER_HID(%u) failed: %s\n",
                hid_id, libusb_error_name(rc));
        return rc;
    }

    /* Send HID report descriptor in <=64-byte chunks per AOA 2.0 spec */
    uint16_t offset = 0;
    while (offset < desc_len) {
        uint16_t chunk = (desc_len - offset > 64) ? 64 : (uint16_t)(desc_len - offset);
        rc = libusb_control_transfer(
            dev->dev_handle,
            LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
            AOA_REQ_SET_HID_REPORT_DESC,
            hid_id,
            offset,
            (unsigned char *)(kGamepadHidReportDesc + offset),
            chunk,
            1000
        );
        if (rc < 0) {
            fprintf(stderr, "[AOA-HID] SET_HID_REPORT_DESC(off=%u) failed: %s\n",
                    offset, libusb_error_name(rc));
            return rc;
        }
        offset = (uint16_t)(offset + chunk);
    }

    dev->gamepad_hid_registered = true;
    dev->gamepad_hid_id = hid_id;
    fprintf(stderr, "[AOA-HID] Registered native Android kernel HID Gamepad (id=%u, desc=%uB)\n",
            hid_id, desc_len);
    return 0;
}

static void LIBUSB_CALL aoa_hid_async_cb(struct libusb_transfer *xfer) {
    free(xfer->buffer);
    libusb_free_transfer(xfer);
}

int aoa_hid_send_gamepad_report(exd_aoa_device_t *dev,
                                const exd_aoa_gamepad_report_t *report) {
    if (!dev || !dev->dev_handle || !dev->gamepad_hid_registered || !report) {
        return LIBUSB_ERROR_INVALID_PARAM;
    }

    /* Asynchronous EP0 control transfer so gamepad reports never stall the render loop */
    size_t buf_len = LIBUSB_CONTROL_SETUP_SIZE + sizeof(*report);
    uint8_t *buf = (uint8_t *)malloc(buf_len);
    if (!buf) {
        return LIBUSB_ERROR_NO_MEM;
    }

    struct libusb_transfer *xfer = libusb_alloc_transfer(0);
    if (!xfer) {
        free(buf);
        return LIBUSB_ERROR_NO_MEM;
    }

    libusb_fill_control_setup(
        buf,
        LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
        AOA_REQ_SEND_HID_EVENT,
        dev->gamepad_hid_id,
        0,
        (uint16_t)sizeof(*report)
    );
    memcpy(buf + LIBUSB_CONTROL_SETUP_SIZE, report, sizeof(*report));
    libusb_fill_control_transfer(xfer, dev->dev_handle, buf, aoa_hid_async_cb, NULL, 200);

    int rc = libusb_submit_transfer(xfer);
    if (rc != 0) {
        free(buf);
        libusb_free_transfer(xfer);
    }
    return rc;
}

void aoa_hid_unregister_gamepad(exd_aoa_device_t *dev) {
    if (!dev || !dev->dev_handle || !dev->gamepad_hid_registered) {
        return;
    }
    libusb_control_transfer(
        dev->dev_handle,
        LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
        AOA_REQ_UNREGISTER_HID,
        dev->gamepad_hid_id,
        0,
        NULL, 0,
        300
    );
    dev->gamepad_hid_registered = false;
}
