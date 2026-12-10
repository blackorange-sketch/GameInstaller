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
#include <sys/stat.h>
#include <sys/types.h>
#include "mspack.h"

typedef struct {
    int n;
    char **name;
    off_t *size, *start;
    FILE **fp;
    off_t off, len;
    int mode; /* 0: як є; 1: до даних дописати "MSCF"; 2: перші 4 байти замінити на "MSCF" */
} VSrc;

typedef struct { int virt; VSrc *v; off_t pos; FILE *fp; } VFile;

static VSrc G;

static off_t vsize(VSrc *v) { return v->len + (v->mode == 1 ? 4 : 0); }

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
    if (mode == MSPACK_SYS_OPEN_READ && strcmp(fn, "virtual:") == 0) { f->virt = 1; f->v = &G; return (struct mspack_file *)f; }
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
    off_t total = vsize(v);
    while (got < bytes && f->pos < total) {
        if (v->mode == 1 && f->pos < 4) { b[got++] = "MSCF"[f->pos]; f->pos++; continue; }
        off_t r = v->mode == 1 ? f->pos - 4 : f->pos;
        int want = bytes - got;
        if ((off_t)want > v->len - r) want = (int)(v->len - r);
        int k = vread_abs(v, v->off + r, b + got, (size_t)want);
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
    off_t t = mode == MSPACK_SYS_SEEK_START ? off : mode == MSPACK_SYS_SEEK_CUR ? f->pos + off : vsize(f->v) + off;
    if (t < 0 || t > vsize(f->v)) return -1;
    f->pos = t; return 0;
}
static off_t s_tell(struct mspack_file *mf) { VFile *f = (VFile *)mf; return !f ? 0 : f->virt ? f->pos : ftello(f->fp); }
static void s_msg(struct mspack_file *f, const char *fmt, ...) { (void)f; (void)fmt; }
static void *s_alloc(struct mspack_system *sys, size_t n) { (void)sys; return malloc(n); }
static void s_free(void *p) { free(p); }
static void s_copy(void *s, void *d, size_t n) { memcpy(d, s, n); }

static struct mspack_system SYS = { s_open, s_close, s_read, s_write, s_seek, s_tell, s_msg, s_alloc, s_free, s_copy, NULL };

static void mkdirs(char *path) {
    for (char *p = path + 1; *p; p++) if (*p == '/') { *p = 0; mkdir(path, 0777); *p = '/'; }
}

static unsigned rd32(const unsigned char *b) { return b[0] | (b[1] << 8) | (b[2] << 16) | ((unsigned)b[3] << 24); }

int main(int argc, char **argv) {
    int extract = 0, mode = -1; const char *outdir = ".", *mapf = NULL;
    int i = 1;
    for (; i < argc; i++) {
        if (!strcmp(argv[i], "--")) { i++; break; }
        else if (!strcmp(argv[i], "-l")) extract = 0;
        else if (!strcmp(argv[i], "-x")) extract = 1;
        else if (!strcmp(argv[i], "-O") && i + 1 < argc) G.off = atoll(argv[++i]);
        else if (!strcmp(argv[i], "-L") && i + 1 < argc) G.len = atoll(argv[++i]);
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
        G.size[k] = st.st_size; G.start[k] = acc; acc += st.st_size;
    }
    if (G.off + G.len > acc) { printf("@@E range %lld+%lld>%lld\n", (long long)G.off, (long long)G.len, (long long)acc); return 2; }

    if (mode < 0) {
        unsigned char h[16] = {0};
        vread_abs(&G, G.off, h, 16);
        if (!memcmp(h, "MSCF", 4)) mode = 0;
        else if (rd32(h + 4) == 0 && rd32(h + 8) > 0x30 && (off_t)rd32(h + 8) <= G.len + 4) mode = 2;
        else if (rd32(h) == 0 && rd32(h + 4) > 0x30 && (off_t)rd32(h + 4) <= G.len + 4) mode = 1;
        else { printf("@@E nocab %02x%02x%02x%02x%02x%02x%02x%02x\n", h[0], h[1], h[2], h[3], h[4], h[5], h[6], h[7]); return 3; }
    }
    G.mode = mode;
    printf("@@M %d\n", mode);

    struct mscab_decompressor *cabd = mspack_create_cab_decompressor(&SYS);
    if (!cabd) return 4;
    struct mscabd_cabinet *cab = cabd->open(cabd, "virtual:");
    if (!cab) { printf("@@E open %d\n", cabd->last_error(cabd)); return 5; }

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

    {
        int nf = 0, nfo = 0; for (struct mscabd_file *f = cab->files; f; f = f->next) nf++;
        printf("@@H len=%u files=%d flags=%d set=%d idx=%d base=%lld next=%p\n", cab->length, nf, cab->flags, cab->set_id, cab->set_index, (long long)cab->base_offset, (void *)cab->next);
        for (struct mscabd_folder *fo = cab->folders; fo; fo = fo->next) {
            if (nfo++ < 6) printf("@@H folder comp=%d blocks=%u\n", fo->comp_type, fo->num_blocks);
        }
        printf("@@H folders=%d region_len=%lld\n", nfo, (long long)G.len);
        unsigned char t[24] = {0}; off_t at = G.off + (off_t)cab->length - (mode == 0 ? 0 : 0);
        if (at + 24 <= acc) { vread_abs(&G, at, t, 24); printf("@@H after-cab@%lld:", (long long)at); for (int q = 0; q < 24; q++) printf(" %02x", t[q]); printf("\n"); }
    }
    long long total = 0, done = 0;
    for (struct mscabd_file *f = cab->files; f; f = f->next) total += f->length;
    int errors = 0;
    for (struct mscabd_file *f = cab->files; f; f = f->next) {
        if (!extract) { printf("@@F %u %s\n", f->length, f->filename); continue; }
        const char *rel = f->filename; char alt[600];
        if (map) {
            char *e; long idx = strtol(f->filename, &e, 10);
            if (*e == 0 && idx >= 0 && idx < nmap && map[idx]) rel = map[idx];
            else { snprintf(alt, sizeof alt, "_unmapped/%s", f->filename); rel = alt; }
        }
        char out[4600]; snprintf(out, sizeof out, "%s/%s", outdir, rel);
        mkdirs(out);
        int err = cabd->extract(cabd, f, out);
        if (err != MSPACK_ERR_OK) { printf("@@E extract %d %s\n", err, rel); errors++; }
        done += f->length;
        printf("@@P %lld %lld %s\n", done, total, rel);
        fflush(stdout);
    }
    cabd->close(cabd, cab);
    mspack_destroy_cab_decompressor(cabd);
    printf("@@D %d\n", errors);
    return errors ? 6 : 0;
}
