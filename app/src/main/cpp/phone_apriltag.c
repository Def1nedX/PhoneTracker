#include <jni.h>
#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "apriltag.h"
#include "apriltag_pose.h"
#include "common/homography.h"
#include "tag36h11.h"

#define TAG_METHOD(name) Java_ru_def1ned_phonetracker_AprilTagNative_##name

typedef struct {
    apriltag_family_t *family;
    apriltag_detector_t *detector;
} tag_context;

JNIEXPORT jlong JNICALL TAG_METHOD(create)(JNIEnv *env, jobject self, jfloat decimate) {
    tag_context *ctx = calloc(1, sizeof(*ctx));
    if (!ctx) return 0;
    ctx->family = tag36h11_create();
    ctx->detector = apriltag_detector_create();
    ctx->detector->quad_decimate = decimate;
    ctx->detector->nthreads = 2;
    apriltag_detector_add_family_bits(ctx->detector, ctx->family, 0);
    return (jlong)(intptr_t) ctx;
}

JNIEXPORT void JNICALL TAG_METHOD(destroy)(JNIEnv *env, jobject self, jlong handle) {
    tag_context *ctx = (tag_context *)(intptr_t) handle;
    if (!ctx) return;
    apriltag_detector_destroy(ctx->detector);
    tag36h11_destroy(ctx->family);
    free(ctx);
}

static jdoubleArray result(JNIEnv *env, double *values, int size) {
    jdoubleArray out = (*env)->NewDoubleArray(env, size);
    if (out) (*env)->SetDoubleArrayRegion(env, out, 0, size, values);
    return out;
}

// One tightly packed Y plane. Never store a JNI or ImageReader buffer in the detector.
JNIEXPORT jdoubleArray JNICALL TAG_METHOD(detect)(JNIEnv *env, jobject self, jlong handle,
                                                 jbyteArray y, jint width, jint height) {
    tag_context *ctx = (tag_context *)(intptr_t) handle;
    if (!ctx || !y || width < 32 || height < 32 ||
        (int64_t) width * height != (*env)->GetArrayLength(env, y)) return NULL;
    jbyte *buf = (*env)->GetByteArrayElements(env, y, NULL);
    if (!buf) return NULL;
    image_u8_t image = { .width = width, .height = height, .stride = width, .buf = (uint8_t *)buf };
    zarray_t *tags = apriltag_detector_detect(ctx->detector, &image);
    (*env)->ReleaseByteArrayElements(env, y, buf, JNI_ABORT);
    if (!tags) return NULL;

    int matches = 0;
    double corners[8];
    for (int i = 0; i < zarray_size(tags); ++i) {
        apriltag_detection_t *d;
        zarray_get(tags, i, &d);
        if (d->id != 0 || d->hamming != 0 || !(d->decision_margin >= 35)) continue;
        memcpy(corners, d->p, sizeof(corners));
        ++matches;
    }
    apriltag_detections_destroy(tags);
    return matches == 1 ? result(env, corners, 8) : NULL;
}

// Rebuild H from the four rectified corners. The original H belongs to the distorted pixels.
// Return both local minima as R (row-major) and t so the caller can reject ambiguity.
JNIEXPORT jdoubleArray JNICALL TAG_METHOD(estimate)(JNIEnv *env, jobject self, jdoubleArray points,
        jdouble side, jdouble fx, jdouble fy, jdouble cx, jdouble cy) {
    if (!points || (*env)->GetArrayLength(env, points) != 8 || !(side > 0 && fx > 0 && fy > 0))
        return NULL;
    apriltag_detection_t tag = {0};
    (*env)->GetDoubleArrayRegion(env, points, 0, 8, &tag.p[0][0]);
    zarray_t *pairs = zarray_create(4 * sizeof(float));
    for (int i = 0; i < 4; ++i) {
        float pair[4] = { i == 1 || i == 2 ? 1 : -1, i < 2 ? 1 : -1,
                          (float)tag.p[i][0], (float)tag.p[i][1] };
        zarray_add(pairs, pair);
    }
    tag.H = homography_compute(pairs, HOMOGRAPHY_COMPUTE_FLAG_SVD);
    zarray_destroy(pairs);
    if (!tag.H) return NULL;
    apriltag_detection_info_t info = { &tag, side, fx, fy, cx, cy };
    apriltag_pose_t pose[2] = {0};
    double err[2], values[24];
    int count = 0;
    estimate_tag_pose_orthogonal_iteration(&info, &err[0], &pose[0], &err[1], &pose[1], 50);
    matd_destroy(tag.H);
    for (int i = 0; i < 2; ++i) {
        if (isfinite(err[i]) && pose[i].R && pose[i].t) {
            memcpy(values + count, pose[i].R->data, 9 * sizeof(double));
            memcpy(values + count + 9, pose[i].t->data, 3 * sizeof(double));
            count += 12;
        }
        matd_destroy(pose[i].R);
        matd_destroy(pose[i].t);
    }
    return count ? result(env, values, count) : NULL;
}
