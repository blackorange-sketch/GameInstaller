/* Copyright (C) GameInstaller contributors. SPDX-License-Identifier: GPL-3.0-or-later */
/* simcab: розпаковка CAB-вмісту інсталяторів Smart Install Maker.
 * Вміст SIM — один CAB без сигнатури «MSCF», що лежить у віртуальному файлі з кількох томів (Setup.exe + packN.pak).
 * Використання:
 *   simcab -l|-x -O <зсув вмісту> -L <довжина> [-M 0|1|2] [-o <каталог>] [-m <файл відповідності>] -- том1 том2 ...
 * -l: список "@@F <розмір> <ім'я>", -x: розпаковка, імена файлів у CAB (індекси) замінюються шляхами з файлу відповідності "idx<TAB>шлях".
 */
#define _FILE_OFFSET_BITS 64
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <stdarg.h>
#include <sys/stat.h>
#include <sys/types.h>
#include "mspack.h"

typedef struct {
    int n;
    char **name;
    off_t *size, *start;
    FILE **fp;
    off_t off, len;
    off_t chunk, rest; int nch;
    int mode; /* 0: як є; 1: до даних дописати "MSCF"; 2: перші 4 байти замінити на "MSCF" */
} VSrc;

typedef struct { int virt; VSrc *v; off_t pos; FILE *fp; off_t off, len; } VFile;

static VSrc G;

static off_t vsize(VFile *f) { return f->len + (f->v->mode == 1 ? 4 : 0); }

static int vread_abs(VSrc *v, off_t a, unsigned char *buf, size_t want) {
    size_t done = 0;
    while (done < want) {
        int i = 0;
        while (i < v->n && !(a >= v->start[i] && a < v->start[i] + v->size[i])) i++;
        if (i >= v->n) break;
        if (!v->fp[i]) { v->fp[i] = fopen(v->name[i], "rb"); if (!v->fp[i]) return -1; }
        off_t inv = a - v->start[i];
        size_t can = (size_t)(v->size[i] - inv);
        if (can > want - done) can = want - done;
        if (fseeko(v->fp[i], inv, SEEK_SET) != 0) return -1;
        size_t r = fread(buf + done, 1, can, v->fp[i]);
        if (r == 0) break;
        done += r; a += r;
    }
    return (int)done;
}

static struct mspack_file *s_open(struct mspack_system *sys, const char *fn, int mode) {
    (void)sys;
    VFile *f = calloc(1, sizeof *f);
    if (!f) return NULL;
    if (mode == MSPACK_SYS_OPEN_READ && strncmp(fn, "virtual:", 8) == 0) {
        int k = atoi(fn + 8);
        f->virt = 1; f->v = &G;
        if (G.chunk > 0) {
            f->off = G.off + (off_t)k * G.chunk;
            f->len = (k == G.nch - 1 && G.rest > 0) ? G.rest : G.chunk;
        } else { f->off = G.off; f->len = G.len; }
        return (struct mspack_file *)f;
    }
    const char *m = mode == MSPACK_SYS_OPEN_READ ? "rb" : mode == MSPACK_SYS_OPEN_WRITE ? "wb" :
                    mode == MSPACK_SYS_OPEN_UPDATE ? "r+b" : "ab";
    f->fp = fopen(fn, m);
    if (!f->fp) { free(f); return NULL; }
    return (struct mspack_file *)f;
}
static void s_close(struct mspack_file *mf) { VFile *f = (VFile *)mf; if (!f) return; if (f->fp) fclose(f->fp); free(f); }
static int s_read(struct mspack_file *mf, void *buf, int bytes) {
    VFile *f = (VFile *)mf;
    if (!f) return -1;
    if (!f->virt) return (int)fread(buf, 1, (size_t)bytes, f->fp);
    VSrc *v = f->v; unsigned char *b = buf; int got = 0;
    off_t total = vsize(f);
    while (got < bytes && f->pos < total) {
        if (v->mode == 1 && f->pos < 4) { b[got++] = "MSCF"[f->pos]; f->pos++; continue; }
        off_t r = v->mode == 1 ? f->pos - 4 : f->pos;
        int want = bytes - got;
        if ((off_t)want > f->len - r) want = (int)(f->len - r);
        int k = vread_abs(v, f->off + r, b + got, (size_t)want);
        if (k < 0) return -1;
        if (k == 0) break;
        if (v->mode == 2) for (int i = 0; i < k; i++) { off_t q = f->pos + i; if (q < 4) b[got + i] = "MSCF"[q]; }
        got += k; f->pos += k;
    }
    return got;
}
static int s_write(struct mspack_file *mf, void *buf, int bytes) {
    VFile *f = (VFile *)mf;
    if (!f || f->virt) return -1;
    return (int)fwrite(buf, 1, (size_t)bytes, f->fp);
}
static int s_seek(struct mspack_file *mf, off_t off, int mode) {
    VFile *f = (VFile *)mf;
    if (!f) return -1;
    if (!f->virt) return fseeko(f->fp, off, mode == MSPACK_SYS_SEEK_START ? SEEK_SET : mode == MSPACK_SYS_SEEK_CUR ? SEEK_CUR : SEEK_END);
    off_t t = mode == MSPACK_SYS_SEEK_START ? off : mode == MSPACK_SYS_SEEK_CUR ? f->pos + off : vsize(f) + off;
    if (t < 0 || t > vsize(f)) return -1;
    f->pos = t; return 0;
}
static off_t s_tell(struct mspack_file *mf) { VFile *f = (VFile *)mf; return !f ? 0 : f->virt ? f->pos : ftello(f->fp); }
static int g_msgs = 0;
static void s_msg(struct mspack_file *f, const char *fmt, ...) {
    (void)f;
    if (g_msgs++ >= 40) return;
    char b[400]; va_list ap; va_start(ap, fmt); vsnprintf(b, sizeof b, fmt, ap); va_end(ap);
    printf("@@L %s\n", b); fflush(stdout);
}
static void *s_alloc(struct mspack_system *sys, size_t n) { (void)sys; return malloc(n); }
static void s_free(void *p) { free(p); }
static void s_copy(void *s, void *d, size_t n) { memcpy(d, s, n); }

static struct mspack_system SYS = { s_open, s_close, s_read, s_write, s_seek, s_tell, s_msg, s_alloc, s_free, s_copy, NULL };

static void mkdirs(char *path) {
    for (char *p = path + 1; *p; p++) if (*p == '/') { *p = 0; mkdir(path, 0777); *p = '/'; }
}

static unsigned rd32(const unsigned char *b) { return b[0] | (b[1] << 8) | (b[2] << 16) | ((unsigned)b[3] << 24); }

int main(int argc, char **argv) {
    int extract = 0, mode = -1; off_t trim = 0; const char *outdir = ".", *mapf = NULL;
    int i = 1;
    for (; i < argc; i++) {
        if (!strcmp(argv[i], "--")) { i++; break; }
        else if (!strcmp(argv[i], "-l")) extract = 0;
        else if (!strcmp(argv[i], "-x")) extract = 1;
        else if (!strcmp(argv[i], "-O") && i + 1 < argc) G.off = atoll(argv[++i]);
        else if (!strcmp(argv[i], "-L") && i + 1 < argc) G.len = atoll(argv[++i]);
        else if (!strcmp(argv[i], "-C") && i + 1 < argc) G.chunk = atoll(argv[++i]);
        else if (!strcmp(argv[i], "-N") && i + 1 < argc) G.nch = atoi(argv[++i]);
        else if (!strcmp(argv[i], "-R") && i + 1 < argc) G.rest = atoll(argv[++i]);
        else if (!strcmp(argv[i], "-T") && i + 1 < argc) trim = atoll(argv[++i]);
        else if (!strcmp(argv[i], "-M") && i + 1 < argc) mode = atoi(argv[++i]);
        else if (!strcmp(argv[i], "-o") && i + 1 < argc) outdir = argv[++i];
        else if (!strcmp(argv[i], "-m") && i + 1 < argc) mapf = argv[++i];
    }
    G.n = argc - i;
    if (G.n <= 0 || G.len <= 0) { fprintf(stderr, "usage\n"); return 2; }
    G.name = calloc(G.n, sizeof(char *)); G.size = calloc(G.n, sizeof(off_t));
    G.start = calloc(G.n, sizeof(off_t)); G.fp = calloc(G.n, sizeof(FILE *));
    off_t acc = 0;
    for (int k = 0; k < G.n; k++) {
        G.name[k] = argv[i + k];
        struct stat st;
        if (stat(G.name[k], &st) != 0) { printf("@@E stat %s\n", G.name[k]); return 2; }
        G.size[k] = st.st_size; if (k == 0) st.st_size -= trim; G.size[k] = st.st_size; G.start[k] = acc; acc += st.st_size;
    }
    if (G.off + G.len > acc) { printf("@@E range %lld+%lld>%lld\n", (long long)G.off, (long long)G.len, (long long)acc); return 2; }

    if (G.chunk > 0 && G.rest > 0) G.nch += 1; /* -N — кількість повних шматків; останній неповний додається */
    if (G.chunk > 0 && G.nch <= 0) G.nch = 1;
    if (mode < 0) {
        unsigned char h[16] = {0};
        vread_abs(&G, G.off, h, 16);
        if (!memcmp(h, "MSCF", 4)) mode = 0;
        else if (rd32(h + 4) == 0 && rd32(h + 8) > 0x30 && (off_t)rd32(h + 8) <= (G.chunk > 0 ? G.chunk : G.len) + 4) mode = 2;
        else if (rd32(h) == 0 && rd32(h + 4) > 0x30 && (off_t)rd32(h + 4) <= (G.chunk > 0 ? G.chunk : G.len) + 4) mode = 1;
        else { printf("@@E nocab %02x%02x%02x%02x%02x%02x%02x%02x\n", h[0], h[1], h[2], h[3], h[4], h[5], h[6], h[7]); return 3; }
    }
    G.mode = mode;
    printf("@@M %d\n", mode);

    struct mscab_decompressor *cabd = mspack_create_cab_decompressor(&SYS);
    if (!cabd) return 4;
    int N = G.chunk > 0 ? G.nch : 1;
    char name[64];
    #define OPENCAB(k) ({ char *nm_ = malloc(32); snprintf(nm_, 32, "virtual:%d", (k)); cabd->open(cabd, nm_); })

    char **map = NULL; int nmap = 0;
    if (extract && mapf) {
        FILE *mf = fopen(mapf, "r"); char line[4096];
        while (mf && fgets(line, sizeof line, mf)) {
            char *tab = strchr(line, '\t'); if (!tab) continue;
            *tab = 0; char *pth = tab + 1; size_t L = strlen(pth);
            while (L && (pth[L - 1] == '\n' || pth[L - 1] == '\r')) pth[--L] = 0;
            int idx = atoi(line);
            if (idx >= nmap) { map = realloc(map, (idx + 1) * sizeof(char *)); for (int q = nmap; q <= idx; q++) map[q] = NULL; nmap = idx + 1; }
            map[idx] = strdup(pth);
        }
        if (mf) fclose(mf);
    }

    /* які імена вже оброблено (імена — числові індекси) */
    long dmax = (nmap > 0 ? nmap : 0) + 4000000L;
    unsigned char *seen = calloc(dmax / 8 + 1, 1);
    long long total = 0, done = 0, nfiles = 0;
    int errors = 0; long long skipped = 0;

    #define MARK(idx) (seen[(idx) >> 3] |= 1 << ((idx) & 7))
    #define SEEN(idx) (seen[(idx) >> 3] & (1 << ((idx) & 7)))
    /* прохід 0: сумарний розмір (кожен шматок окремо, дублікати імен відкидаються) */
    for (int k = 0; k < N; k++) {
        struct mscabd_cabinet *cab = OPENCAB(k);
        if (!cab) { printf("@@E open %d chunk %d\n", cabd->last_error(cabd), k); errors++; continue; }
        if (k == 0) {
            int nf = 0, nfo = 0; for (struct mscabd_file *f = cab->files; f; f = f->next) nf++;
            printf("@@H len=%u files=%d flags=%d set=%d idx=%d chunks=%d\n", cab->length, nf, cab->flags, cab->set_id, cab->set_index, N);
            for (struct mscabd_folder *fo = cab->folders; fo; fo = fo->next) if (nfo++ < 3) printf("@@H folder comp=%d blocks=%u\n", fo->comp_type, fo->num_blocks);
        }
        for (struct mscabd_file *f = cab->files; f; f = f->next) {
            char *e; long idx = strtol(f->filename, &e, 10);
            if (*e == 0 && idx >= 0 && idx < dmax) { if (SEEN(idx)) continue; MARK(idx); }
            total += f->length; nfiles++;
            if (!extract) printf("@@F %u %s\n", f->length, f->filename);
        }
        cabd->close(cabd, cab);
    }
    if (extract) {
        printf("@@T %lld %lld\n", total, nfiles);
        memset(seen, 0, dmax / 8 + 1);
        int k = 0;
        while (k < N) {
            struct mscabd_cabinet *cab = OPENCAB(k);
            if (!cab) { printf("@@E open %d chunk %d\n", cabd->last_error(cabd), k); errors++; k++; continue; }
            /* ланцюжок: наступний шматок приєднуємо, якщо його перший файл — продовження файлу з останньої теки */
            struct mscabd_cabinet *tail = cab; int kk = k;
            while (kk + 1 < N && (tail->flags & 2)) {
                struct mscabd_folder *lf = cab->folders; while (lf && lf->next) lf = lf->next;
                struct mscabd_cabinet *nx = OPENCAB(kk + 1);
                if (!nx) break;
                int cont = 0;
                if (nx->files && lf) for (struct mscabd_file *f = cab->files; f; f = f->next)
                    if (f->folder == lf && strcmp(f->filename, nx->files->filename) == 0) { cont = 1; break; }
                if (!cont) { cabd->close(cabd, nx); break; }
                int e = cabd->append(cabd, tail, nx);
                if (e != MSPACK_ERR_OK) { printf("@@E append %d chunk %d\n", e, kk); cabd->close(cabd, nx); break; }
                tail = nx; kk++;
            }
            for (struct mscabd_file *f = cab->files; f; f = f->next) {
                char *e; long idx = strtol(f->filename, &e, 10);
                int numeric = (*e == 0 && idx >= 0 && idx < dmax);
                if (numeric) { if (SEEN(idx)) continue; MARK(idx); }
                const char *rel = f->filename; char alt[600];
                if (map) {
                    if (numeric && idx < nmap && map[idx]) rel = map[idx];
                    else { snprintf(alt, sizeof alt, "_unmapped/%s", f->filename); rel = alt; }
                }
                char out[4600]; snprintf(out, sizeof out, "%s/%s", outdir, rel);
                mkdirs(out);
                struct stat st0;
                int err = MSPACK_ERR_OK;
                if (stat(out, &st0) == 0 && (unsigned long long)st0.st_size == (unsigned long long)f->length) {
                    skipped++; /* уже розпаковано раніше (відновлення після збою) */
                } else {
                    char part[4700]; snprintf(part, sizeof part, "%s.part", out);
                    err = cabd->extract(cabd, f, part);
                    if (err == MSPACK_ERR_OK) { if (rename(part, out) != 0) err = MSPACK_ERR_WRITE; }
                    else remove(part);
                }
                if (err != MSPACK_ERR_OK) { printf("@@E extract %d chunk %d %s\n", err, k, rel); errors++; }
                done += f->length;
                printf("@@P %lld %lld %s\n", done, total, rel);
                fflush(stdout);
            }
            cabd->close(cabd, cab);
            k = kk + 1;
        }
    }
    mspack_destroy_cab_decompressor(cabd);
    printf("@@S %lld\n", skipped);
    printf("@@D %d\n", errors);
    return errors ? 6 : 0;
}
