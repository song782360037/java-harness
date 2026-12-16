<template>
  <svg class="workspace-landscape" viewBox="0 0 480 164" fill="currentColor" aria-hidden="true">
    <defs>
      <linearGradient id="ridge-mist" x2="0" y2="1">
        <stop stop-color="currentColor" />
        <stop offset="1" stop-color="currentColor" stop-opacity=".08" />
      </linearGradient>
      <path id="fir" d="M0 0 -3 9 -1 8 -5 16 -2 15 -7 23 -1 22 -1 26 1 26 1 22 7 23 2 15 5 16 1 8 3 9Z" />
    </defs>
    <circle class="sun" cx="294" cy="64" r="36" fill="var(--sun)" />
    <g class="haze" stroke="var(--page)" stroke-width="2">
      <path d="M245 67h42m-16 6h50m-18-12h40" />
    </g>
    <g class="distant">
      <path fill="url(#ridge-mist)" opacity=".34" d="M0 147 85 107 112 99 130 85 156 81 203 46 221 58 229 57 261 83 288 93 325 76 364 49 390 59 412 77 480 100V164H0Z" />
      <path opacity=".23" d="M34 160 125 111 153 105 166 91 203 46 190 77 201 70 180 96 200 90 158 124 146 147Z" />
    </g>
    <g class="ridge">
      <path fill="url(#ridge-mist)" opacity=".66" d="M78 164 142 129 173 121 192 104 218 96 233 82 265 104 284 100 312 84 332 87 360 72 392 34 412 54 432 62 480 97V164Z" />
      <path opacity=".38" d="M259 144 310 110 324 112 350 91 392 34 379 70 386 68 359 100 376 94 346 127Z" />
    </g>
    <g class="forest">
      <path opacity=".52" d="M0 164 65 131 112 117 151 125 189 142 213 144 252 157 295 164Z" />
      <path opacity=".78" d="M201 164 239 151 269 146 290 133 321 126 360 108 387 103 433 79 480 95V164Z" />
      <g opacity=".82">
        <use v-for="i in 23" :key="i" href="#fir" :transform="`translate(${256 + i * 7.6} ${154 - i * 2.7}) scale(${.28 + (i * 7 % 11) / 20} 1) translate(0 -26)`" />
      </g>
      <path d="M299 164Q351 149 383 127T480 100V164Z" />
      <use href="#fir" transform="translate(390 94) scale(1.3)" />
      <use href="#fir" transform="translate(411 69) scale(1.9)" />
      <use href="#fir" transform="translate(437 82) scale(1.25)" />
      <use href="#fir" transform="translate(456 47) scale(2.5)" />
    </g>
    <g class="birds" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round">
      <path d="M81 60q6 -1 10 3 2 -6 10 -7" />
      <path d="M122 39q8 0 12 5 4 -7 12 -7" />
      <path d="M154 54q5 0 8 3 3 -4 7 -4" />
    </g>
  </svg>
</template>

<style scoped>
.workspace-landscape {
  --sun: color-mix(in srgb, var(--warning) 46%, #ffd994);
  width: 56%;
  flex: none;
  pointer-events: none;
  color: var(--accent);
  mask-image: linear-gradient(to right, transparent, black 32%, black 93%, transparent);
}
@media (prefers-reduced-motion: no-preference) {
  .sun { animation: sunrise 1.1s var(--ease-settle) backwards; transition: transform .75s var(--ease-settle); }
  .haze { animation: drift 3.2s ease-out backwards; }
  .distant, .ridge, .forest { animation: unfold .7s var(--ease-settle) backwards; }
  .ridge { animation-delay: 65ms; }
  .forest { animation-delay: 125ms; }
  .birds { animation: fly 2.6s var(--ease-settle) backwards; transition: transform .9s var(--ease-settle); }
  .birds path { transform-box: fill-box; transform-origin: center bottom; animation: wings .7s ease-in-out 3; }
  .birds path:nth-child(2) { animation-delay: .15s; }
  .birds path:nth-child(3) { animation-delay: .3s; }
  @keyframes sunrise { from { opacity: .2; transform: translateY(64px); } }
  @keyframes drift { from { transform: translateX(-32px); opacity: 0; } }
  @keyframes unfold { from { opacity: 0; transform: translateY(26px); } }
  @keyframes fly { from { opacity: 0; transform: translate(-76px, 24px); } }
  @keyframes wings { 50% { transform: scaleY(-.6); } }
}
@container chat-panel (max-width: 660px) {
  .workspace-landscape { width: 40%; }
}
@container chat-panel (max-width: 460px) {
  .workspace-landscape { display: none; }
}
</style>
