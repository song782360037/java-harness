<template>
  <svg class="bot-horizon" viewBox="0 0 680 152" fill="currentColor" aria-hidden="true">
    <defs>
      <linearGradient id="bot-mist" x2="0" y2="1">
        <stop stop-color="currentColor" stop-opacity=".24" />
        <stop offset="1" stop-color="currentColor" stop-opacity="0" />
      </linearGradient>
      <path id="bot-pine" d="M0 0 -4 10 -2 9 -7 18 -3 17 -9 26 -1 25 -1 30 1 30 1 25 9 26 3 17 7 18 2 9 4 10Z" />
    </defs>
    <g class="hills">
      <circle cx="501" cy="64" r="25" fill="var(--warning)" opacity=".26" />
      <path d="M0 90 95 62 112 68 152 45 209 76 229 71 275 101 323 100 370 95 412 76 441 84 475 67 504 81 555 48 680 87V146H0Z" fill="url(#bot-mist)" />
      <path d="M0 102 82 77 133 93 164 77 224 98 263 96 345 125 400 108 438 90 475 97 540 71 568 78 680 60V143H0Z" fill="url(#bot-mist)" />
      <path d="M0 80Q75 90 134 107T317 132Q440 127 540 97T680 108V148H0Z" fill="url(#bot-mist)" />
      <g opacity=".27">
        <use href="#bot-pine" transform="translate(98 70) scale(1.2)" />
        <use href="#bot-pine" transform="translate(117 83) scale(.8)" />
        <use href="#bot-pine" transform="translate(133 94) scale(.55)" />
        <use href="#bot-pine" transform="translate(540 82) scale(.65)" />
        <use href="#bot-pine" transform="translate(556 65) scale(1.1)" />
        <use href="#bot-pine" transform="translate(578 51) scale(1.45)" />
        <use href="#bot-pine" transform="translate(597 66) scale(.85)" />
      </g>
    </g>
    <g class="plane">
      <path d="M67 49Q110 16 172 43C227 67 197 78 191 60Q187 43 236 29" fill="none" stroke="currentColor" stroke-width="1.5" stroke-dasharray="3 6" stroke-linecap="round" opacity=".45" />
      <path d="M239 25 271 13 257 39 252 30Z" opacity=".7" />
      <path d="M271 13 252 30 249 37 248 28Z" />
    </g>
  </svg>
</template>

<style scoped>
.bot-horizon {
  position: absolute;
  bottom: -4px;
  width: min(680px, 96cqi);
  color: var(--accent);
  pointer-events: none;
  mask-image: linear-gradient(90deg, transparent, black 22%, black 78%, transparent);
}
@media (prefers-reduced-motion: no-preference) {
  .hills { animation: hills-in .7s var(--ease-settle); }
  .plane { animation: plane-in 1.3s var(--ease-settle); transition: transform .6s var(--ease-settle); }
  @keyframes hills-in { from { opacity: 0; transform: translateY(16px); } }
  @keyframes plane-in { from { opacity: 0; transform: translate(-68px, 22px); } }
}
@container bot-chat (max-width: 480px) {
  .plane { display: none; }
}
</style>
