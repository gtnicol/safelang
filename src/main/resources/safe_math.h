/*
 * The math functions of SAFE for C and WebAssembly. They give the same bits as java.lang.StrictMath,
 * because both are fdlibm (https://netlib.org/fdlibm).
 *
 * ====================================================
 * Copyright (C) 2004 by Sun Microsystems, Inc. All rights reserved.
 *
 * Permission to use, copy, modify, and distribute this
 * software is freely granted, provided that this notice
 * is preserved.
 * ====================================================
 *
 * Changed for SAFE: one file, static functions with the prefix safe_, and words that are read without
 * breaking the aliasing rules of C.
 */
#ifndef SAFE_MATH_H
#define SAFE_MATH_H

/* A sum of products must not be fused, or the last digits change. */
#pragma STDC FP_CONTRACT OFF

typedef int __attribute__((may_alias)) SAFEWord;

#if defined(__BYTE_ORDER__) && __BYTE_ORDER__ == __ORDER_BIG_ENDIAN__
#define SAFE_HI(x) (((SAFEWord*)&(x))[0])
#define SAFE_LO(x) (((SAFEWord*)&(x))[1])
#else
#define SAFE_HI(x) (((SAFEWord*)&(x))[1])
#define SAFE_LO(x) (((SAFEWord*)&(x))[0])
#endif

/* s_scalbn.c */
static const double
sscalbn_two54   =  1.80143985094819840000e+16,
sscalbn_twom54  =  5.55111512312578270212e-17,
sscalbn_huge   = 1.0e+300,
sscalbn_tiny   = 1.0e-300;
static inline double safe_scalbn(double x, int n)
{
        int  k,hx,lx;
        hx = SAFE_HI(x);
        lx = SAFE_LO(x);
        k = (hx&0x7ff00000)>>20;
        if (k==0) {
            if ((lx|(hx&0x7fffffff))==0) return x;
            x *= sscalbn_two54;
            hx = SAFE_HI(x);
            k = ((hx&0x7ff00000)>>20) - 54;
            if (n< -50000) return sscalbn_tiny*x;
            }
        if (k==0x7ff) return x+x;
        k = k+n;
        if (k >  0x7fe) return sscalbn_huge*__builtin_copysign(sscalbn_huge,x);
        if (k > 0)
            {SAFE_HI(x) = (hx&0x800fffff)|(k<<20); return x;}
        if (k <= -54) {
            if (n > 50000)
                return sscalbn_huge*__builtin_copysign(sscalbn_huge,x);
            return sscalbn_tiny*__builtin_copysign(sscalbn_tiny,x);
        }
        k += 54;
        SAFE_HI(x) = (hx&0x800fffff)|(k<<20);
        return x*sscalbn_twom54;
}

/* k_sin.c */
static const double
ksin_half =  5.00000000000000000000e-01,
ksin_S1  = -1.66666666666666324348e-01,
ksin_S2  =  8.33333333332248946124e-03,
ksin_S3  = -1.98412698298579493134e-04,
ksin_S4  =  2.75573137070700676789e-06,
ksin_S5  = -2.50507602534068634195e-08,
ksin_S6  =  1.58969099521155010221e-10;
static inline double safe_kernel_sin(double x, double y, int iy)
{
        double z,r,v;
        int ix;
        ix = SAFE_HI(x)&0x7fffffff;
        if(ix<0x3e400000)
           {if((int)x==0) return x;}
        z        =  x*x;
        v        =  z*x;
        r        =  ksin_S2+z*(ksin_S3+z*(ksin_S4+z*(ksin_S5+z*ksin_S6)));
        if(iy==0) return x+v*(ksin_S1+z*r);
        else      return x-((z*(ksin_half*y-v*r)-y)-v*ksin_S1);
}

/* k_cos.c */
static const double
kcos_one =  1.00000000000000000000e+00,
kcos_C1  =  4.16666666666666019037e-02,
kcos_C2  = -1.38888888888741095749e-03,
kcos_C3  =  2.48015872894767294178e-05,
kcos_C4  = -2.75573143513906633035e-07,
kcos_C5  =  2.08757232129817482790e-09,
kcos_C6  = -1.13596475577881948265e-11;
static inline double safe_kernel_cos(double x, double y)
{
        double a,hz,z,r,qx;
        int ix;
        ix = SAFE_HI(x)&0x7fffffff;
        if(ix<0x3e400000) {
            if(((int)x)==0) return kcos_one;
        }
        z  = x*x;
        r  = z*(kcos_C1+z*(kcos_C2+z*(kcos_C3+z*(kcos_C4+z*(kcos_C5+z*kcos_C6)))));
        if(ix < 0x3FD33333)
            return kcos_one - (0.5*z - (z*r - x*y));
        else {
            if(ix > 0x3fe90000) {
                qx = 0.28125;
            } else {
                SAFE_HI(qx) = ix-0x00200000;
                SAFE_LO(qx) = 0;
            }
            hz = 0.5*z-qx;
            a  = kcos_one-qx;
            return a - (hz - (z*r-x*y));
        }
}

/* k_tan.c */
static const double ktan_T[] = {
                 3.33333333333334091986e-01,
                 1.33333333333201242699e-01,
                 5.39682539762260521377e-02,
                 2.18694882948595424599e-02,
                 8.86323982359930005737e-03,
                 3.59207910759131235356e-03,
                 1.45620945432529025516e-03,
                 5.88041240820264096874e-04,
                 2.46463134818469906812e-04,
                 7.81794442939557092300e-05,
                 7.14072491382608190305e-05,
                -1.85586374855275456654e-05,
                 2.59073051863633712884e-05,
         1.00000000000000000000e+00,
         7.85398163397448278999e-01,
         3.06161699786838301793e-17
};
static inline double safe_kernel_tan(double x, double y, int iy) {
        double z, r, v, w, s;
        int ix, hx;
        hx = SAFE_HI(x);
        ix = hx & 0x7fffffff;
        if (ix < 0x3e300000) {
                if ((int) x == 0) {
                        if (((ix | SAFE_LO(x)) | (iy + 1)) == 0)
                                return ktan_T[13] / __builtin_fabs(x);
                        else {
                                if (iy == 1)
                                        return x;
                                else {
                                        double a, t;
                                        z = w = x + y;
                                        SAFE_LO(z) = 0;
                                        v = y - (z - x);
                                        t = a = -ktan_T[13] / w;
                                        SAFE_LO(t) = 0;
                                        s = ktan_T[13] + t * z;
                                        return t + a * (s + t * v);
                                }
                        }
                }
        }
        if (ix >= 0x3FE59428) {
                if (hx < 0) {
                        x = -x;
                        y = -y;
                }
                z = ktan_T[14] - x;
                w = ktan_T[15] - y;
                x = z + w;
                y = 0.0;
        }
        z = x * x;
        w = z * z;
        r = ktan_T[1] + w * (ktan_T[3] + w * (ktan_T[5] + w * (ktan_T[7] + w * (ktan_T[9] +
                w * ktan_T[11]))));
        v = z * (ktan_T[2] + w * (ktan_T[4] + w * (ktan_T[6] + w * (ktan_T[8] + w * (ktan_T[10] +
                w * ktan_T[12])))));
        s = z * x;
        r = y + z * (s * (r + v) + y);
        r += ktan_T[0] * s;
        w = x + r;
        if (ix >= 0x3FE59428) {
                v = (double) iy;
                return (double) (1 - ((hx >> 30) & 2)) *
                        (v - 2.0 * (x - (w * w / (w + v) - r)));
        }
        if (iy == 1)
                return w;
        else {
                double a, t;
                z = w;
                SAFE_LO(z) = 0;
                v = r - (z - x);
                t = a = -1.0 / w;
                SAFE_LO(t) = 0;
                s = 1.0 + t * z;
                return t + a * (s + t * v);
        }
}

/* k_rem_pio2.c */
static const int krempio2_init_jk[] = {2,3,4,6};
static const double krempio2_PIo2[] = {
  1.57079625129699707031e+00,
  7.54978941586159635335e-08,
  5.39030252995776476554e-15,
  3.28200341580791294123e-22,
  1.27065575308067607349e-29,
  1.22933308981111328932e-36,
  2.73370053816464559624e-44,
  2.16741683877804819444e-51,
};
static const double
krempio2_zero   = 0.0,
krempio2_one    = 1.0,
krempio2_two24   =  1.67772160000000000000e+07,
krempio2_twon24  =  5.96046447753906250000e-08;
static inline int safe_kernel_rem_pio2(double *x, double *y, int e0, int nx, int prec, const int *ipio2)
{
        int jz,jx,jv,jp,jk,carry,n,iq[20],i,j,k,m,q0,ih;
        double z,fw,f[20],fq[20],q[20];
        jk = krempio2_init_jk[prec];
        jp = jk;
        jx =  nx-1;
        jv = (e0-3)/24; if(jv<0) jv=0;
        q0 =  e0-24*(jv+1);
        j = jv-jx; m = jx+jk;
        for(i=0;i<=m;i++,j++) f[i] = (j<0)? krempio2_zero : (double) ipio2[j];
        for (i=0;i<=jk;i++) {
            for(j=0,fw=0.0;j<=jx;j++) fw += x[j]*f[jx+i-j]; q[i] = fw;
        }
        jz = jk;
recompute:
        for(i=0,j=jz,z=q[jz];j>0;i++,j--) {
            fw    =  (double)((int)(krempio2_twon24* z));
            iq[i] =  (int)(z-krempio2_two24*fw);
            z     =  q[j-1]+fw;
        }
        z  = safe_scalbn(z,q0);
        z -= 8.0*__builtin_floor(z*0.125);
        n  = (int) z;
        z -= (double)n;
        ih = 0;
        if(q0>0) {
            i  = (iq[jz-1]>>(24-q0)); n += i;
            iq[jz-1] -= i<<(24-q0);
            ih = iq[jz-1]>>(23-q0);
        }
        else if(q0==0) ih = iq[jz-1]>>23;
        else if(z>=0.5) ih=2;
        if(ih>0) {
            n += 1; carry = 0;
            for(i=0;i<jz ;i++) {
                j = iq[i];
                if(carry==0) {
                    if(j!=0) {
                        carry = 1; iq[i] = 0x1000000- j;
                    }
                } else  iq[i] = 0xffffff - j;
            }
            if(q0>0) {
                switch(q0) {
                case 1:
                       iq[jz-1] &= 0x7fffff; break;
                    case 2:
                       iq[jz-1] &= 0x3fffff; break;
                }
            }
            if(ih==2) {
                z = krempio2_one - z;
                if(carry!=0) z -= safe_scalbn(krempio2_one,q0);
            }
        }
        if(z==krempio2_zero) {
            j = 0;
            for (i=jz-1;i>=jk;i--) j |= iq[i];
            if(j==0) {
                for(k=1;iq[jk-k]==0;k++);
                for(i=jz+1;i<=jz+k;i++) {
                    f[jx+i] = (double) ipio2[jv+i];
                    for(j=0,fw=0.0;j<=jx;j++) fw += x[j]*f[jx+i-j];
                    q[i] = fw;
                }
                jz += k;
                goto recompute;
            }
        }
        if(z==0.0) {
            jz -= 1; q0 -= 24;
            while(iq[jz]==0) { jz--; q0-=24;}
        } else {
            z = safe_scalbn(z,-q0);
            if(z>=krempio2_two24) {
                fw = (double)((int)(krempio2_twon24*z));
                iq[jz] = (int)(z-krempio2_two24*fw);
                jz += 1; q0 += 24;
                iq[jz] = (int) fw;
            } else iq[jz] = (int) z ;
        }
        fw = safe_scalbn(krempio2_one,q0);
        for(i=jz;i>=0;i--) {
            q[i] = fw*(double)iq[i]; fw*=krempio2_twon24;
        }
        for(i=jz;i>=0;i--) {
            for(fw=0.0,k=0;k<=jp&&k<=jz-i;k++) fw += krempio2_PIo2[k]*q[i+k];
            fq[jz-i] = fw;
        }
        switch(prec) {
            case 0:
                fw = 0.0;
                for (i=jz;i>=0;i--) fw += fq[i];
                y[0] = (ih==0)? fw: -fw;
                break;
            case 1:
            case 2:
                fw = 0.0;
                for (i=jz;i>=0;i--) fw += fq[i];
                y[0] = (ih==0)? fw: -fw;
                fw = fq[0]-fw;
                for (i=1;i<=jz;i++) fw += fq[i];
                y[1] = (ih==0)? fw: -fw;
                break;
            case 3:
                for (i=jz;i>0;i--) {
                    fw      = fq[i-1]+fq[i];
                    fq[i]  += fq[i-1]-fw;
                    fq[i-1] = fw;
                }
                for (i=jz;i>1;i--) {
                    fw      = fq[i-1]+fq[i];
                    fq[i]  += fq[i-1]-fw;
                    fq[i-1] = fw;
                }
                for (fw=0.0,i=jz;i>=2;i--) fw += fq[i];
                if(ih==0) {
                    y[0] =  fq[0]; y[1] =  fq[1]; y[2] =  fw;
                } else {
                    y[0] = -fq[0]; y[1] = -fq[1]; y[2] = -fw;
                }
        }
        return n&7;
}

/* e_rem_pio2.c */
static const int erempio2_two_over_pi[] = {
0xA2F983, 0x6E4E44, 0x1529FC, 0x2757D1, 0xF534DD, 0xC0DB62,
0x95993C, 0x439041, 0xFE5163, 0xABDEBB, 0xC561B7, 0x246E3A,
0x424DD2, 0xE00649, 0x2EEA09, 0xD1921C, 0xFE1DEB, 0x1CB129,
0xA73EE8, 0x8235F5, 0x2EBB44, 0x84E99C, 0x7026B4, 0x5F7E41,
0x3991D6, 0x398353, 0x39F49C, 0x845F8B, 0xBDF928, 0x3B1FF8,
0x97FFDE, 0x05980F, 0xEF2F11, 0x8B5A0A, 0x6D1F6D, 0x367ECF,
0x27CB09, 0xB74F46, 0x3F669E, 0x5FEA2D, 0x7527BA, 0xC7EBE5,
0xF17B3D, 0x0739F7, 0x8A5292, 0xEA6BFB, 0x5FB11F, 0x8D5D08,
0x560330, 0x46FC7B, 0x6BABF0, 0xCFBC20, 0x9AF436, 0x1DA9E3,
0x91615E, 0xE61B08, 0x659985, 0x5F14A0, 0x68408D, 0xFFD880,
0x4D7327, 0x310606, 0x1556CA, 0x73A8C9, 0x60E27B, 0xC08C6B,
};
static const int erempio2_npio2_hw[] = {
0x3FF921FB, 0x400921FB, 0x4012D97C, 0x401921FB, 0x401F6A7A, 0x4022D97C,
0x4025FDBB, 0x402921FB, 0x402C463A, 0x402F6A7A, 0x4031475C, 0x4032D97C,
0x40346B9C, 0x4035FDBB, 0x40378FDB, 0x403921FB, 0x403AB41B, 0x403C463A,
0x403DD85A, 0x403F6A7A, 0x40407E4C, 0x4041475C, 0x4042106C, 0x4042D97C,
0x4043A28C, 0x40446B9C, 0x404534AC, 0x4045FDBB, 0x4046C6CB, 0x40478FDB,
0x404858EB, 0x404921FB,
};
static const double
erempio2_zero =  0.00000000000000000000e+00,
erempio2_half =  5.00000000000000000000e-01,
erempio2_two24 =  1.67772160000000000000e+07,
erempio2_invpio2 =  6.36619772367581382433e-01,
erempio2_pio2_1  =  1.57079632673412561417e+00,
erempio2_pio2_1t =  6.07710050650619224932e-11,
erempio2_pio2_2  =  6.07710050630396597660e-11,
erempio2_pio2_2t =  2.02226624879595063154e-21,
erempio2_pio2_3  =  2.02226624871116645580e-21,
erempio2_pio2_3t =  8.47842766036889956997e-32;
static inline int safe_rem_pio2(double x, double *y)
{
        double z,w,t,r,fn;
        double tx[3];
        int e0,i,j,nx,n,ix,hx;
        hx = SAFE_HI(x);
        ix = hx&0x7fffffff;
        if(ix<=0x3fe921fb)
            {y[0] = x; y[1] = 0; return 0;}
        if(ix<0x4002d97c) {
            if(hx>0) {
                z = x - erempio2_pio2_1;
                if(ix!=0x3ff921fb) {
                    y[0] = z - erempio2_pio2_1t;
                    y[1] = (z-y[0])-erempio2_pio2_1t;
                } else {
                    z -= erempio2_pio2_2;
                    y[0] = z - erempio2_pio2_2t;
                    y[1] = (z-y[0])-erempio2_pio2_2t;
                }
                return 1;
            } else {
                z = x + erempio2_pio2_1;
                if(ix!=0x3ff921fb) {
                    y[0] = z + erempio2_pio2_1t;
                    y[1] = (z-y[0])+erempio2_pio2_1t;
                } else {
                    z += erempio2_pio2_2;
                    y[0] = z + erempio2_pio2_2t;
                    y[1] = (z-y[0])+erempio2_pio2_2t;
                }
                return -1;
            }
        }
        if(ix<=0x413921fb) {
            t  = __builtin_fabs(x);
            n  = (int) (t*erempio2_invpio2+erempio2_half);
            fn = (double)n;
            r  = t-fn*erempio2_pio2_1;
            w  = fn*erempio2_pio2_1t;
            if(n<32&&ix!=erempio2_npio2_hw[n-1]) {
                y[0] = r-w;
            } else {
                j  = ix>>20;
                y[0] = r-w;
                i = j-(((SAFE_HI(y[0]))>>20)&0x7ff);
                if(i>16) {
                    t  = r;
                    w  = fn*erempio2_pio2_2;
                    r  = t-w;
                    w  = fn*erempio2_pio2_2t-((t-r)-w);
                    y[0] = r-w;
                    i = j-(((SAFE_HI(y[0]))>>20)&0x7ff);
                    if(i>49)  {
                            t  = r;
                            w  = fn*erempio2_pio2_3;
                            r  = t-w;
                            w  = fn*erempio2_pio2_3t-((t-r)-w);
                            y[0] = r-w;
                    }
                }
            }
            y[1] = (r-y[0])-w;
            if(hx<0)         {y[0] = -y[0]; y[1] = -y[1]; return -n;}
            else         return n;
        }
        if(ix>=0x7ff00000) {
            y[0]=y[1]=x-x; return 0;
        }
        SAFE_LO(z) = SAFE_LO(x);
        e0         = (ix>>20)-1046;
        SAFE_HI(z) = ix - e0*0x100000;
        for(i=0;i<2;i++) {
                tx[i] = (double)((int)(z));
                z     = (z-tx[i])*erempio2_two24;
        }
        tx[2] = z;
        nx = 3;
        while(tx[nx-1]==erempio2_zero) nx--;
        n  =  safe_kernel_rem_pio2(tx,y,e0,nx,2,erempio2_two_over_pi);
        if(hx<0) {y[0] = -y[0]; y[1] = -y[1]; return -n;}
        return n;
}

/* s_sin.c */
static inline double safe_sin(double x)
{
        double y[2],z=0.0;
        int n, ix;
        ix = SAFE_HI(x);
        ix &= 0x7fffffff;
        if(ix <= 0x3fe921fb) return safe_kernel_sin(x,z,0);
        else if (ix>=0x7ff00000) return x-x;
        else {
            n = safe_rem_pio2(x,y);
            switch(n&3) {
                case 0: return  safe_kernel_sin(y[0],y[1],1);
                case 1: return  safe_kernel_cos(y[0],y[1]);
                case 2: return -safe_kernel_sin(y[0],y[1],1);
                default:
                        return -safe_kernel_cos(y[0],y[1]);
            }
        }
}

/* s_cos.c */
static inline double safe_cos(double x)
{
        double y[2],z=0.0;
        int n, ix;
        ix = SAFE_HI(x);
        ix &= 0x7fffffff;
        if(ix <= 0x3fe921fb) return safe_kernel_cos(x,z);
        else if (ix>=0x7ff00000) return x-x;
        else {
            n = safe_rem_pio2(x,y);
            switch(n&3) {
                case 0: return  safe_kernel_cos(y[0],y[1]);
                case 1: return -safe_kernel_sin(y[0],y[1],1);
                case 2: return -safe_kernel_cos(y[0],y[1]);
                default:
                        return  safe_kernel_sin(y[0],y[1],1);
            }
        }
}

/* s_tan.c */
static inline double safe_tan(double x)
{
        double y[2],z=0.0;
        int n, ix;
        ix = SAFE_HI(x);
        ix &= 0x7fffffff;
        if(ix <= 0x3fe921fb) return safe_kernel_tan(x,z,1);
        else if (ix>=0x7ff00000) return x-x;
        else {
            n = safe_rem_pio2(x,y);
            return safe_kernel_tan(y[0],y[1],1-((n&1)<<1));
        }
}

/* s_atan.c */
static const double satan_atanhi[] = {
  4.63647609000806093515e-01,
  7.85398163397448278999e-01,
  9.82793723247329054082e-01,
  1.57079632679489655800e+00,
};
static const double satan_atanlo[] = {
  2.26987774529616870924e-17,
  3.06161699786838301793e-17,
  1.39033110312309984516e-17,
  6.12323399573676603587e-17,
};
static const double satan_aT[] = {
  3.33333333333329318027e-01,
 -1.99999999998764832476e-01,
  1.42857142725034663711e-01,
 -1.11111104054623557880e-01,
  9.09088713343650656196e-02,
 -7.69187620504482999495e-02,
  6.66107313738753120669e-02,
 -5.83357013379057348645e-02,
  4.97687799461593236017e-02,
 -3.65315727442169155270e-02,
  1.62858201153657823623e-02,
};
        static const double
satan_one   = 1.0,
satan_huge   = 1.0e300;
static inline double safe_atan(double x)
{
        double w,s1,s2,z;
        int ix,hx,id;
        hx = SAFE_HI(x);
        ix = hx&0x7fffffff;
        if(ix>=0x44100000) {
            if(ix>0x7ff00000||
                (ix==0x7ff00000&&(SAFE_LO(x)!=0)))
                return x+x;
            if(hx>0) return  satan_atanhi[3]+satan_atanlo[3];
            else     return -satan_atanhi[3]-satan_atanlo[3];
        } if (ix < 0x3fdc0000) {
            if (ix < 0x3e200000) {
                if(satan_huge+x>satan_one) return x;
            }
            id = -1;
        } else {
        x = __builtin_fabs(x);
        if (ix < 0x3ff30000) {
            if (ix < 0x3fe60000) {
                id = 0; x = (2.0*x-satan_one)/(2.0+x);
            } else {
                id = 1; x  = (x-satan_one)/(x+satan_one);
            }
        } else {
            if (ix < 0x40038000) {
                id = 2; x  = (x-1.5)/(satan_one+1.5*x);
            } else {
                id = 3; x  = -1.0/x;
            }
        }}
        z = x*x;
        w = z*z;
        s1 = z*(satan_aT[0]+w*(satan_aT[2]+w*(satan_aT[4]+w*(satan_aT[6]+w*(satan_aT[8]+w*satan_aT[10])))));
        s2 = w*(satan_aT[1]+w*(satan_aT[3]+w*(satan_aT[5]+w*(satan_aT[7]+w*satan_aT[9]))));
        if (id<0) return x - x*(s1+s2);
        else {
            z = satan_atanhi[id] - ((x*(s1+s2) - satan_atanlo[id]) - x);
            return (hx<0)? -z:z;
        }
}

/* e_asin.c */
static const double
easin_one =  1.00000000000000000000e+00,
easin_huge =  1.000e+300,
easin_pio2_hi =  1.57079632679489655800e+00,
easin_pio2_lo =  6.12323399573676603587e-17,
easin_pio4_hi =  7.85398163397448278999e-01,
easin_pS0 =  1.66666666666666657415e-01,
easin_pS1 = -3.25565818622400915405e-01,
easin_pS2 =  2.01212532134862925881e-01,
easin_pS3 = -4.00555345006794114027e-02,
easin_pS4 =  7.91534994289814532176e-04,
easin_pS5 =  3.47933107596021167570e-05,
easin_qS1 = -2.40339491173441421878e+00,
easin_qS2 =  2.02094576023350569471e+00,
easin_qS3 = -6.88283971605453293030e-01,
easin_qS4 =  7.70381505559019352791e-02;
static inline double safe_asin(double x)
{
        double t,w,p,q,c,r,s;
        int hx,ix;
        hx = SAFE_HI(x);
        ix = hx&0x7fffffff;
        if(ix>= 0x3ff00000) {
            if(((ix-0x3ff00000)|SAFE_LO(x))==0)
                return x*easin_pio2_hi+x*easin_pio2_lo;
            return (x-x)/(x-x);
        } else if (ix<0x3fe00000) {
            if(ix<0x3e400000) {
                if(easin_huge+x>easin_one) return x;
            }
            t = x*x;
            p = t*(easin_pS0+t*(easin_pS1+t*(easin_pS2+t*(easin_pS3+t*(easin_pS4+t*easin_pS5)))));
            q = easin_one+t*(easin_qS1+t*(easin_qS2+t*(easin_qS3+t*easin_qS4)));
            w = p/q;
            return x+x*w;
        }
        w = easin_one-__builtin_fabs(x);
        t = w*0.5;
        p = t*(easin_pS0+t*(easin_pS1+t*(easin_pS2+t*(easin_pS3+t*(easin_pS4+t*easin_pS5)))));
        q = easin_one+t*(easin_qS1+t*(easin_qS2+t*(easin_qS3+t*easin_qS4)));
        s = __builtin_sqrt(t);
        if(ix>=0x3FEF3333) {
            w = p/q;
            t = easin_pio2_hi-(2.0*(s+s*w)-easin_pio2_lo);
        } else {
            w  = s;
            SAFE_LO(w) = 0;
            c  = (t-w*w)/(s+w);
            r  = p/q;
            p  = 2.0*s*r-(easin_pio2_lo-2.0*c);
            q  = easin_pio4_hi-2.0*w;
            t  = easin_pio4_hi-(p-q);
        }
        if(hx>0) return t; else return -t;
}

/* e_acos.c */
static const double
eacos_one=  1.00000000000000000000e+00,
eacos_pi =  3.14159265358979311600e+00,
eacos_pio2_hi =  1.57079632679489655800e+00,
eacos_pio2_lo =  6.12323399573676603587e-17,
eacos_pS0 =  1.66666666666666657415e-01,
eacos_pS1 = -3.25565818622400915405e-01,
eacos_pS2 =  2.01212532134862925881e-01,
eacos_pS3 = -4.00555345006794114027e-02,
eacos_pS4 =  7.91534994289814532176e-04,
eacos_pS5 =  3.47933107596021167570e-05,
eacos_qS1 = -2.40339491173441421878e+00,
eacos_qS2 =  2.02094576023350569471e+00,
eacos_qS3 = -6.88283971605453293030e-01,
eacos_qS4 =  7.70381505559019352791e-02;
static inline double safe_acos(double x)
{
        double z,p,q,r,w,s,c,df;
        int hx,ix;
        hx = SAFE_HI(x);
        ix = hx&0x7fffffff;
        if(ix>=0x3ff00000) {
            if(((ix-0x3ff00000)|SAFE_LO(x))==0) {
                if(hx>0) return 0.0;
                else return eacos_pi+2.0*eacos_pio2_lo;
            }
            return (x-x)/(x-x);
        }
        if(ix<0x3fe00000) {
            if(ix<=0x3c600000) return eacos_pio2_hi+eacos_pio2_lo;
            z = x*x;
            p = z*(eacos_pS0+z*(eacos_pS1+z*(eacos_pS2+z*(eacos_pS3+z*(eacos_pS4+z*eacos_pS5)))));
            q = eacos_one+z*(eacos_qS1+z*(eacos_qS2+z*(eacos_qS3+z*eacos_qS4)));
            r = p/q;
            return eacos_pio2_hi - (x - (eacos_pio2_lo-x*r));
        } else  if (hx<0) {
            z = (eacos_one+x)*0.5;
            p = z*(eacos_pS0+z*(eacos_pS1+z*(eacos_pS2+z*(eacos_pS3+z*(eacos_pS4+z*eacos_pS5)))));
            q = eacos_one+z*(eacos_qS1+z*(eacos_qS2+z*(eacos_qS3+z*eacos_qS4)));
            s = __builtin_sqrt(z);
            r = p/q;
            w = r*s-eacos_pio2_lo;
            return eacos_pi - 2.0*(s+w);
        } else {
            z = (eacos_one-x)*0.5;
            s = __builtin_sqrt(z);
            df = s;
            SAFE_LO(df) = 0;
            c  = (z-df*df)/(s+df);
            p = z*(eacos_pS0+z*(eacos_pS1+z*(eacos_pS2+z*(eacos_pS3+z*(eacos_pS4+z*eacos_pS5)))));
            q = eacos_one+z*(eacos_qS1+z*(eacos_qS2+z*(eacos_qS3+z*eacos_qS4)));
            r = p/q;
            w = r*s+c;
            return 2.0*(df+w);
        }
}

/* e_atan2.c */
static const double
eatan2_tiny  = 1.0e-300,
eatan2_zero  = 0.0,
eatan2_pi_o_4  = 7.8539816339744827900E-01,
eatan2_pi_o_2  = 1.5707963267948965580E+00,
eatan2_pi      = 3.1415926535897931160E+00,
eatan2_pi_lo   = 1.2246467991473531772E-16;
static inline double safe_atan2(double y, double x)
{
        double z;
        int k,m,hx,hy,ix,iy;
        unsigned lx,ly;
        hx = SAFE_HI(x); ix = hx&0x7fffffff;
        lx = SAFE_LO(x);
        hy = SAFE_HI(y); iy = hy&0x7fffffff;
        ly = SAFE_LO(y);
        if(((ix|((lx|-lx)>>31))>0x7ff00000)||
           ((iy|((ly|-ly)>>31))>0x7ff00000))
           return x+y;
        if((((unsigned)hx-0x3ff00000u)|lx)==0) return safe_atan(y);
        m = ((hy>>31)&1)|((hx>>30)&2);
        if((iy|ly)==0) {
            switch(m) {
                case 0:
                case 1: return y;
                case 2: return  eatan2_pi+eatan2_tiny;
                case 3: return -eatan2_pi-eatan2_tiny;
            }
        }
        if((ix|lx)==0) return (hy<0)?  -eatan2_pi_o_2-eatan2_tiny: eatan2_pi_o_2+eatan2_tiny;
        if(ix==0x7ff00000) {
            if(iy==0x7ff00000) {
                switch(m) {
                    case 0: return  eatan2_pi_o_4+eatan2_tiny;
                    case 1: return -eatan2_pi_o_4-eatan2_tiny;
                    case 2: return  3.0*eatan2_pi_o_4+eatan2_tiny;
                    case 3: return -3.0*eatan2_pi_o_4-eatan2_tiny;
                }
            } else {
                switch(m) {
                    case 0: return  eatan2_zero  ;
                    case 1: return -eatan2_zero  ;
                    case 2: return  eatan2_pi+eatan2_tiny  ;
                    case 3: return -eatan2_pi-eatan2_tiny  ;
                }
            }
        }
        if(iy==0x7ff00000) return (hy<0)? -eatan2_pi_o_2-eatan2_tiny: eatan2_pi_o_2+eatan2_tiny;
        k = (iy-ix)>>20;
        if(k > 60) z=eatan2_pi_o_2+0.5*eatan2_pi_lo;
        else if(hx<0&&k<-60) z=0.0;
        else z=safe_atan(__builtin_fabs(y/x));
        switch (m) {
            case 0: return       z  ;
            case 1: SAFE_HI(z) ^= 0x80000000;
                    return       z  ;
            case 2: return  eatan2_pi-(z-eatan2_pi_lo);
            default:
                        return  (z-eatan2_pi_lo)-eatan2_pi;
        }
}

/* e_exp.c */
static const double
eexp_one        = 1.0,
eexp_halF[2]        = {0.5,-0.5,},
eexp_huge        = 1.0e+300,
eexp_twom1000= 9.33263618503218878990e-302,
eexp_o_threshold=  7.09782712893383973096e+02,
eexp_u_threshold= -7.45133219101941108420e+02,
eexp_ln2HI[2]   ={ 6.93147180369123816490e-01,
             -6.93147180369123816490e-01,},
eexp_ln2LO[2]   ={ 1.90821492927058770002e-10,
             -1.90821492927058770002e-10,},
eexp_invln2 =  1.44269504088896338700e+00,
eexp_P1   =  1.66666666666666019037e-01,
eexp_P2   = -2.77777777770155933842e-03,
eexp_P3   =  6.61375632143793436117e-05,
eexp_P4   = -1.65339022054652515390e-06,
eexp_P5   =  4.13813679705723846039e-08;
static inline double safe_exp(double x)
{
        double y,hi,lo,c,t;
        int k=0,xsb;
        unsigned hx;
        hx  = SAFE_HI(x);
        xsb = (hx>>31)&1;
        hx &= 0x7fffffff;
        if(hx >= 0x40862E42) {
            if(hx>=0x7ff00000) {
                if(((hx&0xfffff)|SAFE_LO(x))!=0)
                     return x+x;
                else return (xsb==0)? x:0.0;
            }
            if(x > eexp_o_threshold) return eexp_huge*eexp_huge;
            if(x < eexp_u_threshold) return eexp_twom1000*eexp_twom1000;
        }
        if(hx > 0x3fd62e42) {
            if(hx < 0x3FF0A2B2) {
                hi = x-eexp_ln2HI[xsb]; lo=eexp_ln2LO[xsb]; k = 1-xsb-xsb;
            } else {
                k  = (int)(eexp_invln2*x+eexp_halF[xsb]);
                t  = k;
                hi = x - t*eexp_ln2HI[0];
                lo = t*eexp_ln2LO[0];
            }
            x  = hi - lo;
        }
        else if(hx < 0x3e300000)  {
            if(eexp_huge+x>eexp_one) return eexp_one+x;
        }
        else k = 0;
        t  = x*x;
        c  = x - t*(eexp_P1+t*(eexp_P2+t*(eexp_P3+t*(eexp_P4+t*eexp_P5))));
        if(k==0)         return eexp_one-((x*c)/(c-2.0)-x);
        else                 y = eexp_one-((lo-(x*c)/(2.0-c))-hi);
        if(k >= -1021) {
            SAFE_HI(y) += k*0x100000;
            return y;
        } else {
            SAFE_HI(y) += (k+1000)*0x100000;
            return y*eexp_twom1000;
        }
}

/* e_log.c */
static const double
elog_ln2_hi  =  6.93147180369123816490e-01,
elog_ln2_lo  =  1.90821492927058770002e-10,
elog_two54   =  1.80143985094819840000e+16,
elog_Lg1 = 6.666666666666735130e-01,
elog_Lg2 = 3.999999999940941908e-01,
elog_Lg3 = 2.857142874366239149e-01,
elog_Lg4 = 2.222219843214978396e-01,
elog_Lg5 = 1.818357216161805012e-01,
elog_Lg6 = 1.531383769920937332e-01,
elog_Lg7 = 1.479819860511658591e-01;
static double elog_zero   =  0.0;
static inline double safe_log(double x)
{
        double hfsq,f,s,z,R,w,t1,t2,dk;
        int k,hx,i,j;
        unsigned lx;
        hx = SAFE_HI(x);
        lx = SAFE_LO(x);
        k=0;
        if (hx < 0x00100000) {
            if (((hx&0x7fffffff)|lx)==0)
                return -elog_two54/elog_zero;
            if (hx<0) return (x-x)/elog_zero;
            k -= 54; x *= elog_two54;
            hx = SAFE_HI(x);
        }
        if (hx >= 0x7ff00000) return x+x;
        k += (hx>>20)-1023;
        hx &= 0x000fffff;
        i = (hx+0x95f64)&0x100000;
        SAFE_HI(x) = hx|(i^0x3ff00000);
        k += (i>>20);
        f = x-1.0;
        if((0x000fffff&(2+hx))<3) {
            if(f==elog_zero) {
                if(k==0) return elog_zero;
                dk=(double)k;
                return dk*elog_ln2_hi+dk*elog_ln2_lo;
            }
            R = f*f*(0.5-0.33333333333333333*f);
            if(k==0) return f-R; else {dk=(double)k;
                         return dk*elog_ln2_hi-((R-dk*elog_ln2_lo)-f);}
        }
         s = f/(2.0+f);
        dk = (double)k;
        z = s*s;
        i = hx-0x6147a;
        w = z*z;
        j = 0x6b851-hx;
        t1= w*(elog_Lg2+w*(elog_Lg4+w*elog_Lg6));
        t2= z*(elog_Lg1+w*(elog_Lg3+w*(elog_Lg5+w*elog_Lg7)));
        i |= j;
        R = t2+t1;
        if(i>0) {
            hfsq=0.5*f*f;
            if(k==0) return f-(hfsq-s*(hfsq+R)); else
                     return dk*elog_ln2_hi-((hfsq-(s*(hfsq+R)+dk*elog_ln2_lo))-f);
        } else {
            if(k==0) return f-s*(f-R); else
                     return dk*elog_ln2_hi-((s*(f-R)-dk*elog_ln2_lo)-f);
        }
}

/* e_log10.c */
static const double
elog10_two54      =  1.80143985094819840000e+16,
elog10_ivln10     =  4.34294481903251816668e-01,
elog10_log10_2hi  =  3.01029995663611771306e-01,
elog10_log10_2lo  =  3.69423907715893078616e-13;
static double elog10_zero   =  0.0;
static inline double safe_log10(double x)
{
        double y,z;
        int i,k,hx;
        unsigned lx;
        hx = SAFE_HI(x);
        lx = SAFE_LO(x);
        k=0;
        if (hx < 0x00100000) {
            if (((hx&0x7fffffff)|lx)==0)
                return -elog10_two54/elog10_zero;
            if (hx<0) return (x-x)/elog10_zero;
            k -= 54; x *= elog10_two54;
            hx = SAFE_HI(x);
        }
        if (hx >= 0x7ff00000) return x+x;
        k += (hx>>20)-1023;
        i  = ((unsigned)k&0x80000000)>>31;
        hx = (hx&0x000fffff)|((0x3ff-i)<<20);
        y  = (double)(k+i);
        SAFE_HI(x) = hx;
        z  = y*elog10_log10_2lo + elog10_ivln10*safe_log(x);
        return  z+y*elog10_log10_2hi;
}

/* e_pow.c */
#ifndef lint
#endif
static const double
epow_bp[] = {1.0, 1.5,},
epow_dp_h[] = { 0.0, 5.84962487220764160156e-01,},
epow_dp_l[] = { 0.0, 1.35003920212974897128e-08,},
epow_zero    =  0.0,
epow_one        =  1.0,
epow_two        =  2.0,
epow_two53        =  9007199254740992.0,
epow_huge        =  1.0e300,
epow_tiny    =  1.0e-300,
epow_L1  =  5.99999999999994648725e-01,
epow_L2  =  4.28571428578550184252e-01,
epow_L3  =  3.33333329818377432918e-01,
epow_L4  =  2.72728123808534006489e-01,
epow_L5  =  2.30660745775561754067e-01,
epow_L6  =  2.06975017800338417784e-01,
epow_P1   =  1.66666666666666019037e-01,
epow_P2   = -2.77777777770155933842e-03,
epow_P3   =  6.61375632143793436117e-05,
epow_P4   = -1.65339022054652515390e-06,
epow_P5   =  4.13813679705723846039e-08,
epow_lg2  =  6.93147180559945286227e-01,
epow_lg2_h  =  6.93147182464599609375e-01,
epow_lg2_l  = -1.90465429995776804525e-09,
epow_ovt =  8.0085662595372944372e-0017,
epow_cp    =  9.61796693925975554329e-01,
epow_cp_h  =  9.61796700954437255859e-01,
epow_cp_l  = -7.02846165095275826516e-09,
epow_ivln2    =  1.44269504088896338700e+00,
epow_ivln2_h  =  1.44269502162933349609e+00,
epow_ivln2_l  =  1.92596299112661746887e-08;
static inline double safe_pow(double x, double y)
{
        double z,ax,z_h,z_l,p_h,p_l;
        double y1,t1,t2,r,s,t,u,v,w;
        int i,j,k,yisint,n;
        int hx,hy,ix,iy;
        unsigned lx,ly;
        hx = SAFE_HI(x); lx = SAFE_LO(x);
        hy = SAFE_HI(y); ly = SAFE_LO(y);
        ix = hx&0x7fffffff;  iy = hy&0x7fffffff;
        if((iy|ly)==0) return epow_one;
        if(ix > 0x7ff00000 || ((ix==0x7ff00000)&&(lx!=0)) ||
           iy > 0x7ff00000 || ((iy==0x7ff00000)&&(ly!=0)))
                return x+y;
        yisint  = 0;
        if(hx<0) {
            if(iy>=0x43400000) yisint = 2;
            else if(iy>=0x3ff00000) {
                k = (iy>>20)-0x3ff;
                if(k>20) {
                    j = ly>>(52-k);
                    if((unsigned)j<<(52-k)==ly) yisint = 2-(j&1);
                } else if(ly==0) {
                    j = iy>>(20-k);
                    if((j<<(20-k))==iy) yisint = 2-(j&1);
                }
            }
        }
        if(ly==0) {
            if (iy==0x7ff00000) {
                if(((ix-0x3ff00000)|lx)==0)
                    return  y - y;
                else if (ix >= 0x3ff00000)
                    return (hy>=0)? y: epow_zero;
                else
                    return (hy<0)?-y: epow_zero;
            }
            if(iy==0x3ff00000) {
                if(hy<0) return epow_one/x; else return x;
            }
            if(hy==0x40000000) return x*x;
            if(hy==0x3fe00000) {
                if(hx>=0)
                return __builtin_sqrt(x);
            }
        }
        ax   = __builtin_fabs(x);
        if(lx==0) {
            if(ix==0x7ff00000||ix==0||ix==0x3ff00000){
                z = ax;
                if(hy<0) z = epow_one/z;
                if(hx<0) {
                    if(((ix-0x3ff00000)|yisint)==0) {
                        z = (z-z)/(z-z);
                    } else if(yisint==1)
                        z = -z;
                }
                return z;
            }
        }
        n = (hx>>31)+1;
        if((n|yisint)==0) return (x-x)/(x-x);
        s = epow_one;
        if((n|(yisint-1))==0) s = -epow_one;
        if(iy>0x41e00000) {
            if(iy>0x43f00000){
                if(ix<=0x3fefffff) return (hy<0)? epow_huge*epow_huge:epow_tiny*epow_tiny;
                if(ix>=0x3ff00000) return (hy>0)? epow_huge*epow_huge:epow_tiny*epow_tiny;
            }
            if(ix<0x3fefffff) return (hy<0)? s*epow_huge*epow_huge:s*epow_tiny*epow_tiny;
            if(ix>0x3ff00000) return (hy>0)? s*epow_huge*epow_huge:s*epow_tiny*epow_tiny;
            t = ax-epow_one;
            w = (t*t)*(0.5-t*(0.3333333333333333333333-t*0.25));
            u = epow_ivln2_h*t;
            v = t*epow_ivln2_l-w*epow_ivln2;
            t1 = u+v;
            SAFE_LO(t1) = 0;
            t2 = v-(t1-u);
        } else {
            double ss,s2,s_h,s_l,t_h,t_l;
            n = 0;
            if(ix<0x00100000)
                {ax *= epow_two53; n -= 53; ix = SAFE_HI(ax); }
            n  += ((ix)>>20)-0x3ff;
            j  = ix&0x000fffff;
            ix = j|0x3ff00000;
            if(j<=0x3988E) k=0;
            else if(j<0xBB67A) k=1;
            else {k=0;n+=1;ix -= 0x00100000;}
            SAFE_HI(ax) = ix;
            u = ax-epow_bp[k];
            v = epow_one/(ax+epow_bp[k]);
            ss = u*v;
            s_h = ss;
            SAFE_LO(s_h) = 0;
            t_h = epow_zero;
            SAFE_HI(t_h)=((ix>>1)|0x20000000)+0x00080000+(k<<18);
            t_l = ax - (t_h-epow_bp[k]);
            s_l = v*((u-s_h*t_h)-s_h*t_l);
            s2 = ss*ss;
            r = s2*s2*(epow_L1+s2*(epow_L2+s2*(epow_L3+s2*(epow_L4+s2*(epow_L5+s2*epow_L6)))));
            r += s_l*(s_h+ss);
            s2  = s_h*s_h;
            t_h = 3.0+s2+r;
            SAFE_LO(t_h) = 0;
            t_l = r-((t_h-3.0)-s2);
            u = s_h*t_h;
            v = s_l*t_h+t_l*ss;
            p_h = u+v;
            SAFE_LO(p_h) = 0;
            p_l = v-(p_h-u);
            z_h = epow_cp_h*p_h;
            z_l = epow_cp_l*p_h+p_l*epow_cp+epow_dp_l[k];
            t = (double)n;
            t1 = (((z_h+z_l)+epow_dp_h[k])+t);
            SAFE_LO(t1) = 0;
            t2 = z_l-(((t1-t)-epow_dp_h[k])-z_h);
        }
        y1  = y;
        SAFE_LO(y1) = 0;
        p_l = (y-y1)*t1+y*t2;
        p_h = y1*t1;
        z = p_l+p_h;
        j = SAFE_HI(z);
        i = SAFE_LO(z);
        if (j>=0x40900000) {
            if(((j-0x40900000)|i)!=0)
                return s*epow_huge*epow_huge;
            else {
                if(p_l+epow_ovt>z-p_h) return s*epow_huge*epow_huge;
            }
        } else if((j&0x7fffffff)>=0x4090cc00 ) {
            if(((j-0xc090cc00)|i)!=0)
                return s*epow_tiny*epow_tiny;
            else {
                if(p_l<=z-p_h) return s*epow_tiny*epow_tiny;
            }
        }
        i = j&0x7fffffff;
        k = (i>>20)-0x3ff;
        n = 0;
        if(i>0x3fe00000) {
            n = j+(0x00100000>>(k+1));
            k = ((n&0x7fffffff)>>20)-0x3ff;
            t = epow_zero;
            SAFE_HI(t) = (n&~(0x000fffff>>k));
            n = ((n&0x000fffff)|0x00100000)>>(20-k);
            if(j<0) n = -n;
            p_h -= t;
        }
        t = p_l+p_h;
        SAFE_LO(t) = 0;
        u = t*epow_lg2_h;
        v = (p_l-(t-p_h))*epow_lg2+t*epow_lg2_l;
        z = u+v;
        w = v-(z-u);
        t  = z*z;
        t1  = z - t*(epow_P1+t*(epow_P2+t*(epow_P3+t*(epow_P4+t*epow_P5))));
        r  = (z*t1)/(t1-epow_two)-(w+z*w);
        z  = epow_one-(r-z);
        j  = SAFE_HI(z);
        j += n*0x100000;
        if((j>>20)<=0) z = safe_scalbn(z,n);
        else SAFE_HI(z) += n*0x100000;
        return s*z;
}

#endif
