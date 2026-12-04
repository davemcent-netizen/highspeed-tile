#include <errno.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <unistd.h>

#ifndef AF_QIPCRTR
#define AF_QIPCRTR 42
#endif

#define QRTR_PORT_CTRL        0xfffffffeU
#define QRTR_TYPE_NEW_SERVER  4U
#define QRTR_TYPE_NEW_LOOKUP  9U

#define QMI_SVC_NAS           3U
#define QMI_FLAG_REQ          0x00U
#define QMI_FLAG_RESP         0x02U

#define QMI_NAS_SET_SSP       0x0033U
#define QMI_NAS_GET_SSP       0x0034U
#define QMI_NAS_BIND_SUBS     0x0045U

#define TLV_RESULT            0x02U
#define TLV_MODE_PREF         0x11U
#define TLV_CHANGE_DUR        0x17U
#define TLV_EXT_LTE_BAND      0x24U
#define TLV_NR_COMBINED       0x2BU
#define TLV_NR_OP_MODE        0x2EU
#define TLV_NR_SA_BAND        0x2FU
#define TLV_NR_NSA_BAND       0x30U

#define MODE_LTE_ONLY         0x0010U
#define MODE_NR5G_ONLY        0x0040U
#define MODE_LTE_NR5G         0x0050U

struct sockaddr_qrtr_u {
    uint16_t sq_family;
    uint32_t sq_node;
    uint32_t sq_port;
};

struct qrtr_ctrl_pkt_u {
    uint32_t cmd;
    uint32_t service;
    uint32_t instance;
    uint32_t node;
    uint32_t port;
};

struct ssp_info {
    int has_mode;
    uint16_t mode_pref;
    int has_lte;
    size_t lte_len;
    uint8_t lte_mask[64];
    int has_nr_comb;
    size_t nr_comb_len;
    uint8_t nr_comb_mask[64];
    int has_nr_sa;
    size_t nr_sa_len;
    uint8_t nr_sa_mask[64];
    int has_nr_nsa;
    size_t nr_nsa_len;
    uint8_t nr_nsa_mask[64];
};

static uint16_t s_txn = 1;

static uint16_t rd16(const uint8_t *p) {
    return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}

static void wr16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v & 0xFFU);
    p[1] = (uint8_t)((v >> 8) & 0xFFU);
}

static void wr32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v & 0xFFU);
    p[1] = (uint8_t)((v >> 8) & 0xFFU);
    p[2] = (uint8_t)((v >> 16) & 0xFFU);
    p[3] = (uint8_t)((v >> 24) & 0xFFU);
}

static size_t append_tlv(uint8_t *buf, size_t off, uint8_t type, const void *val, uint16_t len) {
    buf[off++] = type;
    wr16(buf + off, len);
    off += 2;
    if (len > 0 && val != NULL) {
        memcpy(buf + off, val, len);
        off += len;
    }
    return off;
}

static void set_band_bit(uint8_t *mask, size_t mask_len, int band) {
    if (band <= 0) return;
    size_t bit = (size_t)(band - 1);
    size_t byte_idx = bit / 8U;
    if (byte_idx < mask_len) {
        mask[byte_idx] |= (uint8_t)(1U << (bit % 8U));
    }
}

static int has_band_bit(const uint8_t *mask, size_t mask_len, int band) {
    if (band <= 0) return 0;
    size_t bit = (size_t)(band - 1);
    size_t byte_idx = bit / 8U;
    if (byte_idx >= mask_len) return 0;
    return (mask[byte_idx] & (uint8_t)(1U << (bit % 8U))) != 0;
}

static int count_set_bits(const uint8_t *mask, size_t mask_len) {
    int c = 0;
    for (size_t i = 0; i < mask_len; i++) {
        uint8_t v = mask[i];
        while (v) {
            c += (v & 1U);
            v >>= 1;
        }
    }
    return c;
}

static void print_bands(const char *label, const uint8_t *mask, size_t mask_len) {
    printf("%s=", label);
    int first = 1;
    for (size_t b = 0; b < mask_len * 8U; b++) {
        if (mask[b / 8U] & (uint8_t)(1U << (b % 8U))) {
            if (!first) putchar(',');
            printf("%zu", b + 1);
            first = 0;
        }
    }
    if (first) printf("none");
}

static int qrtr_find_nas(int fd, struct sockaddr_qrtr_u *out) {
    struct sockaddr_qrtr_u me;
    socklen_t mlen = sizeof(me);
    memset(&me, 0, sizeof(me));
    if (getsockname(fd, (struct sockaddr *)&me, &mlen) < 0) {
        return -1;
    }

    struct sockaddr_qrtr_u ctrl;
    memset(&ctrl, 0, sizeof(ctrl));
    ctrl.sq_family = AF_QIPCRTR;
    ctrl.sq_node = me.sq_node;
    ctrl.sq_port = QRTR_PORT_CTRL;

    struct qrtr_ctrl_pkt_u req;
    memset(&req, 0, sizeof(req));
    req.cmd = QRTR_TYPE_NEW_LOOKUP;
    req.service = QMI_SVC_NAS;
    req.instance = 0;

    if (sendto(fd, &req, sizeof(req), 0, (struct sockaddr *)&ctrl, sizeof(ctrl)) < 0) {
        return -1;
    }

    int found = 0;
    for (int tries = 0; tries < 32; tries++) {
        struct pollfd pfd = { .fd = fd, .events = POLLIN };
        int pr = poll(&pfd, 1, 1200);
        if (pr <= 0) break;

        struct qrtr_ctrl_pkt_u rsp;
        struct sockaddr_qrtr_u src;
        socklen_t slen = sizeof(src);
        ssize_t n = recvfrom(fd, &rsp, sizeof(rsp), 0, (struct sockaddr *)&src, &slen);
        if (n < (ssize_t)sizeof(rsp)) continue;
        if (rsp.cmd != QRTR_TYPE_NEW_SERVER) continue;

        if (rsp.service == 0 && rsp.node == 0 && rsp.port == 0) {
            break; /* end of lookup list */
        }
        if (rsp.service == QMI_SVC_NAS && !found) {
            out->sq_family = AF_QIPCRTR;
            out->sq_node = rsp.node;
            out->sq_port = rsp.port;
            found = 1;
        }
    }
    return found ? 0 : -1;
}

static int qmi_transact(int fd, const struct sockaddr_qrtr_u *dst,
                        uint16_t msg_id, const uint8_t *tlvs, uint16_t tlv_len,
                        uint8_t *resp_buf, size_t resp_cap, size_t *resp_len,
                        uint16_t *qmi_res, uint16_t *qmi_err) {
    uint8_t pkt[1024];
    if ((size_t)tlv_len + 7U > sizeof(pkt)) return -1;

    uint16_t txn = s_txn++;
    if (s_txn == 0) s_txn = 1;

    pkt[0] = QMI_FLAG_REQ;
    wr16(pkt + 1, txn);
    wr16(pkt + 3, msg_id);
    wr16(pkt + 5, tlv_len);
    if (tlv_len > 0 && tlvs != NULL) {
        memcpy(pkt + 7, tlvs, tlv_len);
    }

    if (sendto(fd, pkt, (size_t)tlv_len + 7U, 0,
               (const struct sockaddr *)dst, sizeof(*dst)) < 0) {
        return -1;
    }

    *qmi_res = 0xFFFFU;
    *qmi_err = 0xFFFFU;

    for (int tries = 0; tries < 40; tries++) {
        struct pollfd pfd = { .fd = fd, .events = POLLIN };
        int pr = poll(&pfd, 1, 2500);
        if (pr <= 0) return -2;

        struct sockaddr_qrtr_u src;
        socklen_t slen = sizeof(src);
        ssize_t n = recvfrom(fd, resp_buf, resp_cap, 0, (struct sockaddr *)&src, &slen);
        if (n < 7) continue;
        if (resp_buf[0] != QMI_FLAG_RESP) continue; /* skip unsolicited indications */
        if (rd16(resp_buf + 1) != txn) continue;
        if (rd16(resp_buf + 3) != msg_id) continue;

        uint16_t r_tlv_len = rd16(resp_buf + 5);
        if ((size_t)r_tlv_len + 7U > (size_t)n) return -3;
        *resp_len = (size_t)r_tlv_len;

        /* Parse standard TLV 0x02 Result Code */
        size_t off = 7;
        size_t end = 7U + (size_t)r_tlv_len;
        while (off + 3U <= end) {
            uint8_t t = resp_buf[off];
            uint16_t l = rd16(resp_buf + off + 1);
            off += 3;
            if (off + l > end) break;
            if (t == TLV_RESULT && l >= 4) {
                *qmi_res = rd16(resp_buf + off);
                *qmi_err = rd16(resp_buf + off + 2);
                return 0;
            }
            off += l;
        }
        return 0;
    }
    return -2;
}

static int bind_subscription(int fd, const struct sockaddr_qrtr_u *nas, uint8_t sub_idx) {
    uint8_t tlvs[16];
    uint8_t resp[256];
    size_t rlen = 0;
    uint16_t res = 0, err = 0;

    /* Standard QMI_NAS_BIND_SUBSCRIPTION: TLV 0x01 = uint8 (0=Primary/SIM1, 1=Secondary/SIM2) */
    size_t len = append_tlv(tlvs, 0, 0x01, &sub_idx, 1);
    int rc = qmi_transact(fd, nas, QMI_NAS_BIND_SUBS, tlvs, (uint16_t)len,
                          resp, sizeof(resp), &rlen, &res, &err);
    if (rc == 0 && res == 0) return 0;

    /* Fallback: 4-byte uint32 subscription ID on firmware variants that widen TLV 0x01 */
    uint8_t sub32[4];
    wr32(sub32, (uint32_t)sub_idx);
    len = append_tlv(tlvs, 0, 0x01, sub32, 4);
    rc = qmi_transact(fd, nas, QMI_NAS_BIND_SUBS, tlvs, (uint16_t)len,
                      resp, sizeof(resp), &rlen, &res, &err);
    if (rc == 0 && res == 0) return 0;

    fprintf(stderr, "BIND_SUBS failed rc=%d res=0x%04x err=0x%04x\n", rc, res, err);
    return -1;
}

static int get_ssp(int fd, const struct sockaddr_qrtr_u *nas, struct ssp_info *info) {
    memset(info, 0, sizeof(*info));
    info->lte_len = 32;
    info->nr_comb_len = 64;
    info->nr_sa_len = 64;
    info->nr_nsa_len = 64;

    uint8_t resp[1024];
    size_t rlen = 0;
    uint16_t res = 0, err = 0;

    int rc = qmi_transact(fd, nas, QMI_NAS_GET_SSP, NULL, 0,
                          resp, sizeof(resp), &rlen, &res, &err);
    if (rc != 0 || res != 0) {
        fprintf(stderr, "GET_SSP failed rc=%d res=0x%04x err=0x%04x\n", rc, res, err);
        return -1;
    }

    size_t off = 7;
    size_t end = 7U + rlen;
    while (off + 3U <= end) {
        uint8_t t = resp[off];
        uint16_t l = rd16(resp + off + 1);
        off += 3;
        if (off + l > end) break;

        if (t == TLV_MODE_PREF && l >= 2) {
            info->has_mode = 1;
            info->mode_pref = rd16(resp + off);
        } else if (t == TLV_EXT_LTE_BAND && l > 0 && l <= sizeof(info->lte_mask)) {
            info->has_lte = 1;
            info->lte_len = l;
            memcpy(info->lte_mask, resp + off, l);
        } else if (t == TLV_NR_COMBINED && l > 0 && l <= sizeof(info->nr_comb_mask)) {
            info->has_nr_comb = 1;
            info->nr_comb_len = l;
            memcpy(info->nr_comb_mask, resp + off, l);
        } else if (t == TLV_NR_SA_BAND && l > 0 && l <= sizeof(info->nr_sa_mask)) {
            info->has_nr_sa = 1;
            info->nr_sa_len = l;
            memcpy(info->nr_sa_mask, resp + off, l);
        } else if (t == TLV_NR_NSA_BAND && l > 0 && l <= sizeof(info->nr_nsa_mask)) {
            info->has_nr_nsa = 1;
            info->nr_nsa_len = l;
            memcpy(info->nr_nsa_mask, resp + off, l);
        }
        off += l;
    }
    return 0;
}

static int send_ssp_raw(int fd, const struct sockaddr_qrtr_u *nas,
                        const uint8_t *tlvs, size_t tlv_len,
                        uint16_t *out_res, uint16_t *out_err) {
    uint8_t resp[512];
    size_t rlen = 0;
    int rc = qmi_transact(fd, nas, QMI_NAS_SET_SSP, tlvs, (uint16_t)tlv_len,
                          resp, sizeof(resp), &rlen, out_res, out_err);
    return (rc == 0 && *out_res == 0) ? 0 : -1;
}

static int apply_n78_only(int fd, const struct sockaddr_qrtr_u *nas, const struct ssp_info *cur) {
    size_t nr_len = cur->has_nr_sa ? cur->nr_sa_len : 64U;
    size_t comb_len = cur->has_nr_comb ? cur->nr_comb_len : 64U;

    uint8_t mode[2];
    wr16(mode, MODE_NR5G_ONLY);
    uint8_t dur = 1;    /* permanent */
    uint8_t nr_op = 2;  /* SA only */

    uint8_t sa_n78[64];
    uint8_t zero64[64];
    memset(sa_n78, 0, sizeof(sa_n78));
    memset(zero64, 0, sizeof(zero64));
    set_band_bit(sa_n78, nr_len, 78);

    uint8_t tlvs[512];
    uint16_t res = 0, err = 0;

    /* Strategy 1: Narrow SA-only n78 + NR-only mode + empty NSA mask */
    size_t off = 0;
    off = append_tlv(tlvs, off, TLV_MODE_PREF, mode, 2);
    off = append_tlv(tlvs, off, TLV_CHANGE_DUR, &dur, 1);
    off = append_tlv(tlvs, off, TLV_NR_OP_MODE, &nr_op, 1);
    off = append_tlv(tlvs, off, TLV_NR_SA_BAND, sa_n78, (uint16_t)nr_len);
    off = append_tlv(tlvs, off, TLV_NR_NSA_BAND, zero64, (uint16_t)nr_len);
    if (send_ssp_raw(fd, nas, tlvs, off, &res, &err) == 0) {
        printf("SET_N78 ok (strategy=1)\n");
        return 0;
    }
    fprintf(stderr, "Strategy 1 rejected: res=0x%04x err=0x%04x\n", res, err);

    /* Strategy 2: Omit zero NSA mask (some firmwares reject all-zero bitmap) */
    off = 0;
    off = append_tlv(tlvs, off, TLV_MODE_PREF, mode, 2);
    off = append_tlv(tlvs, off, TLV_CHANGE_DUR, &dur, 1);
    off = append_tlv(tlvs, off, TLV_NR_OP_MODE, &nr_op, 1);
    off = append_tlv(tlvs, off, TLV_NR_SA_BAND, sa_n78, (uint16_t)nr_len);
    if (send_ssp_raw(fd, nas, tlvs, off, &res, &err) == 0) {
        printf("SET_N78 ok (strategy=2)\n");
        return 0;
    }
    fprintf(stderr, "Strategy 2 rejected: res=0x%04x err=0x%04x\n", res, err);

    /* Strategy 3: Combined NR bitmap 0x2B + NR-only mode */
    memset(sa_n78, 0, sizeof(sa_n78));
    set_band_bit(sa_n78, comb_len, 78);
    off = 0;
    off = append_tlv(tlvs, off, TLV_MODE_PREF, mode, 2);
    off = append_tlv(tlvs, off, TLV_CHANGE_DUR, &dur, 1);
    off = append_tlv(tlvs, off, TLV_NR_OP_MODE, &nr_op, 1);
    off = append_tlv(tlvs, off, TLV_NR_COMBINED, sa_n78, (uint16_t)comb_len);
    if (send_ssp_raw(fd, nas, tlvs, off, &res, &err) == 0) {
        printf("SET_N78 ok (strategy=3)\n");
        return 0;
    }
    fprintf(stderr, "Strategy 3 rejected: res=0x%04x err=0x%04x\n", res, err);
    return -1;
}

static int apply_b5_n28(int fd, const struct sockaddr_qrtr_u *nas, const struct ssp_info *cur) {
    size_t lte_len = cur->has_lte ? cur->lte_len : 32U;
    size_t nr_len = cur->has_nr_sa ? cur->nr_sa_len : 64U;
    size_t comb_len = cur->has_nr_comb ? cur->nr_comb_len : 64U;

    uint8_t mode[2];
    wr16(mode, MODE_LTE_NR5G);
    uint8_t dur = 1;    /* permanent */
    uint8_t nr_op = 0;  /* SA + NSA */

    uint8_t lte_b5[64];
    uint8_t nr_n28[64];
    memset(lte_b5, 0, sizeof(lte_b5));
    memset(nr_n28, 0, sizeof(nr_n28));
    set_band_bit(lte_b5, lte_len, 5);
    set_band_bit(nr_n28, nr_len, 28);

    uint8_t tlvs[512];
    uint16_t res = 0, err = 0;

    /* Strategy 1: LTE B5 + NR28 SA/NSA + LTE+NR mode */
    size_t off = 0;
    off = append_tlv(tlvs, off, TLV_MODE_PREF, mode, 2);
    off = append_tlv(tlvs, off, TLV_CHANGE_DUR, &dur, 1);
    off = append_tlv(tlvs, off, TLV_EXT_LTE_BAND, lte_b5, (uint16_t)lte_len);
    off = append_tlv(tlvs, off, TLV_NR_OP_MODE, &nr_op, 1);
    off = append_tlv(tlvs, off, TLV_NR_SA_BAND, nr_n28, (uint16_t)nr_len);
    off = append_tlv(tlvs, off, TLV_NR_NSA_BAND, nr_n28, (uint16_t)nr_len);
    if (send_ssp_raw(fd, nas, tlvs, off, &res, &err) == 0) {
        printf("SET_B5N28 ok (strategy=1)\n");
        return 0;
    }
    fprintf(stderr, "Strategy 1 rejected: res=0x%04x err=0x%04x\n", res, err);

    /* Strategy 2: Combined NR bitmap 0x2B */
    memset(nr_n28, 0, sizeof(nr_n28));
    set_band_bit(nr_n28, comb_len, 28);
    off = 0;
    off = append_tlv(tlvs, off, TLV_MODE_PREF, mode, 2);
    off = append_tlv(tlvs, off, TLV_CHANGE_DUR, &dur, 1);
    off = append_tlv(tlvs, off, TLV_EXT_LTE_BAND, lte_b5, (uint16_t)lte_len);
    off = append_tlv(tlvs, off, TLV_NR_OP_MODE, &nr_op, 1);
    off = append_tlv(tlvs, off, TLV_NR_COMBINED, nr_n28, (uint16_t)comb_len);
    if (send_ssp_raw(fd, nas, tlvs, off, &res, &err) == 0) {
        printf("SET_B5N28 ok (strategy=2)\n");
        return 0;
    }
    fprintf(stderr, "Strategy 2 rejected: res=0x%04x err=0x%04x\n", res, err);
    return -1;
}

static void print_status(const struct ssp_info *info) {
    const uint8_t *nr_ref = info->has_nr_sa ? info->nr_sa_mask : info->nr_comb_mask;
    size_t nr_len = info->has_nr_sa ? info->nr_sa_len : info->nr_comb_len;

    int is_n78 = (info->mode_pref == MODE_NR5G_ONLY)
                 && has_band_bit(nr_ref, nr_len, 78)
                 && !has_band_bit(nr_ref, nr_len, 28);

    printf("STATE=%s\n", is_n78 ? "N78" : "B5N28");
    printf("MODE=0x%04x ", info->mode_pref);
    print_bands("LTE", info->lte_mask, info->lte_len);
    printf(" ");
    if (info->has_nr_sa) {
        print_bands("NR_SA", info->nr_sa_mask, info->nr_sa_len);
        printf(" ");
    }
    if (info->has_nr_nsa) {
        print_bands("NR_NSA", info->nr_nsa_mask, info->nr_nsa_len);
        printf(" ");
    }
    if (!info->has_nr_sa && info->has_nr_comb) {
        print_bands("NR", info->nr_comb_mask, info->nr_comb_len);
        printf(" ");
    }
    printf("LENS=%zu/%zu/%zu COUNT_SA=%d\n",
           info->lte_len, info->nr_sa_len, info->nr_comb_len,
           count_set_bits(nr_ref, nr_len));
}

int main(int argc, char **argv) {
    const char *cmd = (argc >= 2) ? argv[1] : "status";
    uint8_t sub_idx = (argc >= 3) ? (uint8_t)atoi(argv[2]) : 1U; /* Default SIM 2 (sub 1) */

    int fd = socket(AF_QIPCRTR, SOCK_DGRAM, 0);
    if (fd < 0) {
        fprintf(stderr, "socket(AF_QIPCRTR) failed: %s\n", strerror(errno));
        return 2;
    }

    struct sockaddr_qrtr_u bind_addr;
    memset(&bind_addr, 0, sizeof(bind_addr));
    bind_addr.sq_family = AF_QIPCRTR;
    if (bind(fd, (struct sockaddr *)&bind_addr, sizeof(bind_addr)) < 0) {
        fprintf(stderr, "bind(AF_QIPCRTR) failed: %s\n", strerror(errno));
        close(fd);
        return 3;
    }

    struct sockaddr_qrtr_u nas;
    memset(&nas, 0, sizeof(nas));
    if (qrtr_find_nas(fd, &nas) != 0) {
        fprintf(stderr, "QRTR NAS lookup failed\n");
        close(fd);
        return 4;
    }

    if (bind_subscription(fd, &nas, sub_idx) != 0) {
        close(fd);
        return 5;
    }

    struct ssp_info cur;
    if (get_ssp(fd, &nas, &cur) != 0) {
        close(fd);
        return 6;
    }

    if (strcmp(cmd, "status") == 0) {
        print_status(&cur);
        close(fd);
        return 0;
    }

    int rc = -1;
    if (strcmp(cmd, "n78") == 0) {
        rc = apply_n78_only(fd, &nas, &cur);
    } else if (strcmp(cmd, "b5n28") == 0) {
        rc = apply_b5_n28(fd, &nas, &cur);
    } else {
        fprintf(stderr, "usage: %s [status|n78|b5n28] [sub_idx]\n", argv[0]);
        close(fd);
        return 1;
    }

    if (rc != 0) {
        close(fd);
        return 7;
    }

    usleep(300000);
    struct ssp_info after;
    if (get_ssp(fd, &nas, &after) == 0) {
        print_status(&after);
    }
    close(fd);
    return 0;
}
