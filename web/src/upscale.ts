// 선명하게 키우기의 그리기(PC 만, 켤 때 받는 나중 조각): 영상을 창 픽셀 크기로 키울 때 브라우저의 쌍선형만 쓰지 않고 샤프닝을 함께 한다(한 번의 그리기).
// 샤프닝 식은 AMD FidelityFX Super Resolution 1 의 RCAS(MIT, NOTICE)를 줄여 옮긴 것이다. 캔버스는 2D 길과 따로 둔 둘째 OffscreenCanvas.
// GPU 가 밀리면(울타리가 다음 프레임까지 안 끝남) 세기만 한다 — 켜고 끄는 판단은 hq.ts.

const VS = `#version 300 es
out vec2 v;void main(){vec2 p=vec2(float((gl_VertexID&1)<<2),float((gl_VertexID&2)<<1));v=p*.5;gl_Position=vec4(p-1.,0.,1.);}`;

// 창 픽셀마다 쌍선형으로 가운데와 위아래좌우(창 1픽셀 떨어진 곳)를 읽어 세운다. 둘레의 최소·최대를 넘지 않는 세기까지만(-.1875 = RCAS 의 상한 -(1/4 - 1/16)).
// 영상 질감은 위가 0 행이라 v.y 를 뒤집는다. d = 창 1픽셀의 질감 좌표 크기, k = 1 이면 세우고 0 이면 세우지 않는다.
const FS = `#version 300 es
precision highp float;uniform sampler2D t;uniform vec2 d;uniform float k;in vec2 v;out vec4 o;
void main(){vec2 u=vec2(v.x,1.-v.y);vec3 b=texture(t,u-vec2(0,d.y)).rgb,x0=texture(t,u-vec2(d.x,0)).rgb,e=texture(t,u).rgb,
f=texture(t,u+vec2(d.x,0)).rgb,h=texture(t,u+vec2(0,d.y)).rgb,n=min(min(b,x0),min(f,h)),x=max(max(b,x0),max(f,h)),
l=max(-min(n,e)/(4.*x+1e-4),(1.-max(x,e))/(4.*n-4.-1e-4));
float w=max(-.1875,min(max(l.r,max(l.g,l.b)),0.))*k;o=vec4((w*(b+x0+f+h)+e)/(4.*w+1.),1.);}`;

/** 앞 그리기에서 이보다 짧게 지났으면 밀렸는지 보지 않는다: 60fps 간격(16.7ms)보다 촘촘히 몰아 그리는 때는 GPU 탓이 아니다. */
const JUDGE_MS = 12;

export class Upscaler {
  private readonly gl: WebGL2RenderingContext;
  private readonly dLoc: WebGLUniformLocation | null;
  private readonly kLoc: WebGLUniformLocation | null;
  private fence: WebGLSync | null = null;
  private at = 0;
  /** 앞 프레임의 GPU 일이 이번 프레임까지 안 끝난 수와, 그것을 본 프레임 수(부르는 쪽이 비운다). */
  behindN = 0;
  judgedN = 0;
  lost = false;

  constructor(private readonly canvas: OffscreenCanvas) {
    const gl = canvas.getContext("webgl2", { alpha: false, antialias: false, depth: false, stencil: false, desynchronized: true, preserveDrawingBuffer: false });
    if (!gl) throw new Error("no_webgl2");
    this.gl = gl;
    canvas.addEventListener("webglcontextlost", (e) => { e.preventDefault(); this.lost = true; });
    const p = gl.createProgram()!;
    for (const [type, text] of [[gl.VERTEX_SHADER, VS], [gl.FRAGMENT_SHADER, FS]] as const) {
      const s = gl.createShader(type)!;
      gl.shaderSource(s, text);
      gl.compileShader(s);
      if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) throw new Error(`shader ${gl.getShaderInfoLog(s)?.slice(0, 80)}`);
      gl.attachShader(p, s);
    }
    gl.linkProgram(p);
    if (!gl.getProgramParameter(p, gl.LINK_STATUS)) throw new Error("link");
    gl.useProgram(p);
    this.dLoc = gl.getUniformLocation(p, "d");
    this.kLoc = gl.getUniformLocation(p, "k");
    gl.bindTexture(gl.TEXTURE_2D, gl.createTexture());
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
  }

  /** 그림 하나(프레임, 또는 멈춘 화면이면 2D 캔버스)를 w×h(창 픽셀)로 키워 그린다. 프레임은 부르는 쪽이 닫는다. */
  draw(src: VideoFrame | OffscreenCanvas, w: number, h: number): void {
    const gl = this.gl, now = performance.now();
    if (this.fence) {
      if (now - this.at > JUDGE_MS) { this.judgedN++; if (gl.getSyncParameter(this.fence, gl.SYNC_STATUS) !== gl.SIGNALED) this.behindN++; }
      gl.deleteSync(this.fence);
      this.fence = null;
    }
    this.at = now;
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, src);
    this.redraw(w, h);
    this.fence = gl.fenceSync(gl.SYNC_GPU_COMMANDS_COMPLETE, 0);
    gl.flush();
  }

  /** 마지막 그림을 다시 그린다: 멈춘 화면에서 창 크기가 바뀔 때, 또는 같은 처리 안에서 캔버스를 읽을 때.
   *  [plain] 이면 세우지 않는다: 영상 크기로 그리면 원본 그대로다. */
  redraw(w = this.canvas.width, h = this.canvas.height, plain = false): void {
    const gl = this.gl;
    if (this.canvas.width !== w || this.canvas.height !== h) { this.canvas.width = w; this.canvas.height = h; }
    gl.viewport(0, 0, w, h);
    gl.uniform2f(this.dLoc, 1 / w, 1 / h);
    gl.uniform1f(this.kLoc, plain ? 0 : 1);
    gl.drawArrays(gl.TRIANGLES, 0, 3);
  }
}
