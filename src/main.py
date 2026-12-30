import os;
import sys;
import re;
import argparse;
import urllib.request;
from llm import SarcasticTherapist;

VOICE_URLS = {
    "en_US-ryan-medium": {
        "onnx": "https://huggingface.co/rhasspy/piper-voices/resolve/main/en/en_US/ryan/medium/en_US-ryan-medium.onnx",
        "json": "https://huggingface.co/rhasspy/piper-voices/resolve/main/en/en_US/ryan/medium/en_US-ryan-medium.onnx.json"
    },
    "en_US-lessac-medium": {
        "onnx": "https://huggingface.co/rhasspy/piper-voices/resolve/main/en/en_US/lessac/medium/en_US-lessac-medium.onnx",
        "json": "https://huggingface.co/rhasspy/piper-voices/resolve/main/en/en_US/lessac/medium/en_US-lessac-medium.onnx.json"
    }
};

def ensure_voice_downloaded( voice_name: str, models_dir: str ) -> str:
    # Resolve aliases
    alias_map = {
        "ryan": "en_US-ryan-medium",
        "lessac": "en_US-lessac-medium",
        "voice": "en_US-lessac-medium"
    };
    canonical = alias_map.get( voice_name.replace( ".onnx", "" ), voice_name.replace( ".onnx", "" ) );
    
    os.makedirs( models_dir, exist_ok=True );
    onnx_path = os.path.join( models_dir, f"{canonical}.onnx" );
    json_path = os.path.join( models_dir, f"{canonical}.onnx.json" );
    
    if ( os.path.exists( onnx_path ) and os.path.exists( json_path ) ):
        return onnx_path;
        
    if ( canonical not in VOICE_URLS ):
        # Check if user provided an already existing path
        if ( os.path.exists( onnx_path ) ):
            return onnx_path;
        print( f"Error: Unknown voice '{voice_name}'. Available automatic downloads: {list( VOICE_URLS.keys() )}" );
        sys.exit( 1 );
        
    urls = VOICE_URLS[ canonical ];
    print( f"Voice '{canonical}' not found locally. Downloading on first use..." );
    for ext, url in [ ( ".onnx", urls[ "onnx" ] ), ( ".onnx.json", urls[ "json" ] ) ]:
        target = os.path.join( models_dir, f"{canonical}{ext}" );
        if ( not os.path.exists( target ) ):
            print( f"  Downloading {os.path.basename( target )}..." );
            urllib.request.urlretrieve( url, target );
    print( "Download complete!" );
    return onnx_path;

def main():
    parser = argparse.ArgumentParser(
        description="SarcasmTherapy: A playfully sarcastic AI therapist companion powered by Ollama.",
        formatter_class=argparse.RawDescriptionHelpFormatter
    );
    parser.add_argument(
        "--text",
        action="store_true",
        help="Bypass the ASR (STT/TTS) audio pipeline and interact purely via terminal text."
    );
    parser.add_argument(
        "--voice",
        type=str,
        default="en_US-ryan-medium",
        help="Select Piper TTS voice name or alias (e.g. 'en_US-ryan-medium', 'ryan', 'lessac'). Default: en_US-ryan-medium."
    );
    parser.add_argument(
        "--therapy-mode",
        type=str,
        choices=[ "dbt", "cbt" ],
        default=None,
        help="Override therapy modality from config.json ('dbt' or 'cbt')."
    );
    parser.add_argument(
        "--config",
        type=str,
        default=None,
        help="Path to config.json file."
    );
    parser.add_argument(
        "--debug",
        action="store_true",
        help="Enable debug logging (e.g. show underlying ALSA/audio driver diagnostics)."
    );
    args = parser.parse_args();

    therapist = SarcasticTherapist(
        therapy_mode=args.therapy_mode,
        config_path=args.config if args.config else os.path.join( os.path.dirname( __file__ ), "..", "config.json" )
    );

    # Text-only mode: bypasses audio pipeline, STT, and TTS entirely
    if ( args.text ):
        print( "Therapy mode on (Text mode). Type 'exit', 'quit', or 'stop' to end." );
        print( "\n: Therapy: ", end="", flush=True );
        for chunk in therapist.initial_greeting_stream():
            print( chunk, end="", flush=True );
        print( "\n" );

        try:
            while True:
                user_input = input( "?: " ).strip();
                if ( not user_input ):
                    continue;

                clean_text = re.sub( r'[^\w\s]', '', user_input.lower() ).strip();
                if ( clean_text in [ "exit", "quit", "goodbye", "stop" ] ):
                    print( "\tBye!" );
                    sys.exit( 0 );

                print( "\n: Therapy: ", end="", flush=True );
                for chunk in therapist.chat_stream( user_input ):
                    print( chunk, end="", flush=True );
                print( "\n" );
        except ( KeyboardInterrupt, EOFError ):
            print( "\n\tBye!" );
            sys.exit( 0 );

    # Default Voice mode (ASR STT/TTS pipeline)
    from audio import AudioPipeline;
    
    if ( not args.debug ):
        print( "Initializing SarcasmTherapy Voice Bot... (Run with --debug to see ALSA logs)" );
    else:
        print( "Initializing SarcasmTherapy Voice Bot in DEBUG mode..." );
    
    models_dir = os.path.join( os.path.dirname( __file__ ), "..", "models" );
    model_path = ensure_voice_downloaded( args.voice, models_dir );
        
    print( f"Using voice: {os.path.basename( model_path )}" );
    audio_pipeline = AudioPipeline( model_path, debug=args.debug );
    
    print( "Therapy mode on. Speak into the microphone. (Say 'stop', 'exit', or press Ctrl+C to quit)" );
    
    # 1. Dynamically generated initial greeting from Qwen
    print( "\n: Therapy: ", end="", flush=True );
    greeting_stream = therapist.initial_greeting_stream();
    audio_pipeline.speak( greeting_stream );
    
    try:
        while True:
            user_text = audio_pipeline.listen_and_transcribe();
            
            if ( user_text ):
                print( f"\nYou: {user_text}" );
                
                # Check for exit commands in speech
                clean_text = re.sub( r'[^\w\s]', '', user_text.lower() ).strip();
                if ( clean_text in [ "exit", "quit", "goodbye", "stop" ] ):
                    print( "\tBye!" );
                    sys.exit( 0 );
                
                print( "\n: Therapy: ", end="", flush=True );
                
                # Generate and speak
                text_generator = therapist.chat_stream( user_text );
                audio_pipeline.speak( text_generator );
                
    except KeyboardInterrupt:
        print( "\nExiting..." );
        sys.exit( 0 );
        
if __name__ == "__main__":
    main();
