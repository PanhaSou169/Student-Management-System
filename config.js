/* =====================================================================
   config.js  -  the ONLY place where you point the website to the backend
   ---------------------------------------------------------------------
   Option A (recommended, nothing to configure):
       The Java server also serves these files, so leave it empty:
           window.SMS_API_BASE = "";
   Option B (website hosted somewhere else, e.g. Netlify / GitHub Pages):
       Put your real backend link here, WITHOUT a trailing slash:
           window.SMS_API_BASE = "https://your-backend.up.railway.app";
       Then check that   https://your-backend.up.railway.app/api/health   opens
       in the browser and shows {"status":"ok",...}
   ===================================================================== */
//window.SMS_API_BASE = "";
