// 演示医生头像，按医生编号展示固定插画。
function portrait(id) {
  const style = (Number(id) - 1) % 3;
  const hair = ['#263d54','#4c5361','#523c43'][style];
  const back = ['#dcf1fa','#e3e9fc','#ffebdb'][style];
  const cut = [
    'M27 43Q18 26 29 19Q34 8 55 11Q78 10 74 32L71 44L67 31Q62 29 60 24Q51 32 34 32L30 44Z',
    'M27 45Q18 18 36 17Q44 7 61 13Q79 18 72 45L68 42Q70 30 62 26Q43 32 34 27Q29 33 31 42Z',
    'M28 47Q19 21 43 14Q75 10 73 46Q69 29 56 26Q51 35 33 37Z'
  ][style];
  const svg = document.createElementNS('http://www.w3.org/2000/svg','svg');
  svg.setAttribute('viewBox','0 0 100 100');
  svg.setAttribute('aria-hidden','true');
  svg.innerHTML = `
    <circle cx="50" cy="50" r="50" fill="${back}"/>
    ${style===2?'<path d="M25 41Q24 11 50 11Q75 11 76 43L81 73H19Z" fill="#523c43"/>':''}
    <path d="M8 100Q10 73 40 70H60Q90 73 92 100" fill="white"/>
    <path d="M34 72L50 105L66 72" fill="${style===2?'#65cbbc':'#6297bf'}"/>
    <path d="M41 59H59V74L50 82L41 74Z" fill="#f1b38d"/>
    <g fill="#ffd1ae"><circle cx="28" cy="46" r="6"/><circle cx="72" cy="46" r="6"/>
    <rect x="28" y="19" width="44" height="50" rx="22"/></g>
    <path fill="${hair}" d="${cut}"/>
    <path d="M35 40Q39 37 43 39M57 39Q62 37 65 40" fill="none" stroke="${hair}" stroke-width="2" stroke-linecap="round"/>
    <g fill="#302a32"><ellipse cx="40" cy="46" rx="2" ry="2.6"/><ellipse cx="60" cy="46" rx="2" ry="2.6"/></g>
    <path d="M46 57Q50 61 54 57" fill="none" stroke="#af5d4f" stroke-linecap="round" stroke-width="2"/>
    ${style===1?'<g stroke="#3e4c62" fill="none" stroke-width="2"><circle cx="40" cy="46" r="8"/><circle cx="60" cy="46" r="8"/><path d="M48 45h4"/></g>':''}
    <path d="M39 70L32 77L36 82H30L45 100M61 70L68 77L64 82H70L55 100" fill="none" stroke="#d9e4ef" stroke-width="2"/>
    <path d="M36 71Q25 73 26 88M64 71Q76 72 73 89M20 99Q20 84 27 87Q33 88 33 99" fill="none" stroke="#365673" stroke-width="3"/>
    <circle cx="73" cy="89" r="5" fill="#79b4ba" stroke="#365673" stroke-width="2"/>`;
  return svg;
}
